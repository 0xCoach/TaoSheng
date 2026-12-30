#include "mel.h"
#include "coherence.hpp"
#include <new>

// One session per simultaneous inference. Only the caller stores the original audio.
namespace {
struct Review {
    ts09::Analyzer<4096> spectrum;
    ts09::History history;
#ifndef __ANDROID__
    bool complete=false;
#endif
    ts09::Coherence context;
};
struct Session {
    tiny::Scratch mel;
    tiny::Plan plan;
    Review* review=nullptr;
    explicit Session(const float* f) : plan(f) {}
    ~Session() { delete review; }
};
}
extern "C" size_t ts_scene_bytes() { return sizeof(Session)+sizeof(Review); }
extern "C" size_t ts_base_bytes() { return sizeof(Session); }
extern "C" void ts_trim(void* session) {
    if (!session) return;
    auto& s=*static_cast<Session*>(session);
    delete s.review;
    s.review=nullptr;
}
extern "C" void* ts_create(const float* filters,size_t length) {
    if(!filters || length!=128*512) return nullptr;
    for(size_t i=0;i<length;i++) if (!std::isfinite(filters[i]) || filters[i]<0.f) return nullptr;
    auto* s=new(std::nothrow) Session(filters);
    if(s && !s->plan.valid) { delete s; return nullptr; }
    return s;
}
extern "C" void ts_destroy(void* session) {delete static_cast<Session*>(session);}
extern "C" int ts_mel(void* session,const int16_t* pcm,int count,float* dest,size_t capacity) {
    if(!session || !pcm || count<1 || count>48000 || !dest) return 0;
    int frames=(std::max(count,16000)+159)/160;
    if(capacity<size_t(128*frames)) return 0;
    auto& s=*static_cast<Session*>(session);
    s.mel.prepare(pcm,count);
    s.plan.transform(s.mel.y,dest,frames);
    std::memset(s.mel.y,0,sizeof(s.mel.y));
    return frames;
}
// Buffer sizes are counts of elements. Never infer samples by padding incomplete history.
extern "C" int ts_scene(void* session,const int16_t* pcm,size_t samples,
                         float* channels,size_t acap,float* guard,size_t gcap,float* co,size_t ccap) {
    if(!session || !pcm || samples<96000 || samples>288000 || samples%48000) return 0;
    const int n=int(samples/48000);
    if(!channels || acap<size_t(n*70) || !co || ccap<209 || (guard && gcap<size_t(n*12*37)))return 0;
    auto& handle=*static_cast<Session*>(session);
    if (!handle.review) handle.review=new(std::nothrow) Review;
    if (!handle.review) return 0;
    auto& s=*handle.review;
#ifndef __ANDROID__
    s.complete=false;
#endif
    for(int i=0;i<n;i++) {
        if(!s.history.observe(i,pcm+i*48000,48000,s.spectrum))return 0;
        s.spectrum.describe(11,channels+i*70);
    }
    if(guard&&!s.history.describe(n,guard))return 0;
    if(!s.context.compute(s.history,n,co))return 0;
#ifndef __ANDROID__
    s.complete=(n==6);
#endif
    return n;
}
