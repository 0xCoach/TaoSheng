// Build as one translation unit, accessing the saved scene history only after media is detected.
#include "ts_audio.cpp"
#include "decision.hpp"
#include "listener.hpp"
#include "near.hpp"
#include <memory>
#include <iterator>
static_assert(sizeof(ts_report)==60);
static_assert(sizeof(ts_review)==12);
static int analyze_impl(void*,const int16_t*,size_t,const float*,size_t,ts_report*,size_t,int32_t*,ts_review*,bool);
extern "C" int ts_labels(size_t count,const float* scores,size_t length,ts_report* out,size_t bytes) {
    return analyze_impl(nullptr,nullptr,count,scores,length,out,bytes,nullptr,nullptr,true);
}
extern "C" int ts_inspect(void* session,const int16_t* pcm,size_t count,const float* scores,size_t length,
                           ts_report* out,size_t bytes,ts_review* info,size_t capacity) {
    if(!info || capacity<sizeof(ts_review)){
        if(out&&bytes>=sizeof(ts_report))*out={};
        return 0;
    }
    *info={-1,-1,-1};
    ts_review pending{-1,-1,-1};
    if(!analyze_impl(session,pcm,count,scores,length,out,bytes,&pending.focus_sample,&pending,false))return 0;
    *info=pending;return 1;
}
static_assert(std::size(weights::mel_weights)==std::size(weights::mel_bins));
static_assert(std::size(weights::fx_proj)==311*20);
static_assert(std::size(weights::fast_proj)==84*8);
static_assert(std::size(weights::gate_w)==116);
static_assert(std::size(weights::context_w)==80*211);

extern "C" const char* ts_expected_onnx_sha256() {return weights::sha;}
extern "C" void* ts_open() {
    std::unique_ptr<float[]> f(new(std::nothrow) float[128*512]{});
    if(!f)return nullptr;
    for(size_t i=0;i<std::size(weights::mel_bins);i++)f[weights::mel_bins[i]]=weights::mel_weights[i];
    return ts_create(f.get(),128*512);
}
extern "C" int ts_decide(void* session,const int16_t* pcm,size_t count,
                         const float* scores,size_t length,ts_report* report,size_t report_size_bytes) {
    return ts_decide_with_focus(session,pcm,count,scores,length,report,report_size_bytes,nullptr);
}
extern "C" int ts_decide_with_focus(void* session,const int16_t* pcm,size_t count,
                         const float* scores,size_t length,ts_report* report,size_t report_size_bytes,
                         int32_t* focus_sample) {
    return analyze_impl(session,pcm,count,scores,length,report,report_size_bytes,focus_sample,nullptr,false);
}
static int analyze_impl(void* session,const int16_t* pcm,size_t count,const float* scores,size_t length,
                        ts_report* report,size_t report_size_bytes,int32_t* focus_sample,ts_review* detail,bool labels_only) {
    if(focus_sample)*focus_sample=-1;
    if(!report||report_size_bytes<sizeof(ts_report))return 0;
    *report={}; // A zero version marks failure.
    if((!labels_only&&(!session||!pcm))||!scores||!count||count>TS_MAX_BLOCK)return 0;
    int n=int(count/TS_WINDOW),rows=n+int(count%TS_WINDOW!=0);
    if(length!=size_t(rows*TS_ROW))return 0;
    ts_report out{};
    out.abi=1;out.valid_samples=uint32_t(count);out.rows=rows;
    out.media=n>=2?0:-1;out.media_samples=n>=2?n*TS_WINDOW:0;
    out.interruption=-1;out.check_row=-1;
    for(int i=0;i<rows;i++){
        const float* p=scores+TS_ROW*i;
        for(int j=0;j<TS_ROW;j++){
            if(!std::isfinite(p[j]))return 0;
            if(j<40||j>=56){if(p[j]<0||p[j]>1)return 0;}
            else if(std::abs(p[j])>1.e6f)return 0;
        }
        out.labels[i]=taocue::daily(p);
        out.child_cue|=p[0]>=.80f||p[36]>=.85f;
    }
    if(labels_only){
        out.media=-1;out.media_samples=0;
        *report=out;
        return 1;
    }
    if(n>=2){
        taocue::Context ctx(scores,n);
        if(ctx.plan()){
            float channels[420],co[209];
            if(ts_scene(session,pcm,n*TS_WINDOW,channels,420,nullptr,0,co,209)!=n)return 0;
            if(!std::all_of(channels,channels+70*n,[](float x){return std::isfinite(x);}))return 0;
            out.reviewed=1;out.media=ctx.classify(channels,co,detail?&detail->supported_media:nullptr);
            if(detail&&!out.media)detail->supported_media=-1;
            if(out.media&&n==6){
                float g[6*12*37];
                if(!static_cast<Session*>(session)->review->history.describe(n,g))return 0;
                if(!std::all_of(g,g+6*12*37,[](float x){return std::isfinite(x);}))return 0;
                float changes[72*36];
                if constexpr(weights::voice_bins[0]==73.f){
                    ts09::localChange(static_cast<Session*>(session)->review->history,changes);
                    if(!std::all_of(changes,changes+72*36,[](float x){return std::isfinite(x);}))return 0;
                }
                float margin=0;
                int candidate=-1;
                out.check_row=taocue::listener(g,changes,focus_sample,&margin,&candidate);
                out.interruption=out.check_row>=0;
                if(detail&&detail->supported_media==1&&!out.interruption&&!out.child_cue){
                    float extra[72*48];
                    ts09::nearby(static_cast<Session*>(session)->review->history,extra);
                    if(!std::all_of(extra,extra+72*48,[](float x){return std::isfinite(x);}))return 0;
                    taocue::rescue(g,changes,extra,margin,&detail->soft_sample);
                }
            }
        }
    }
    *report=out;
    return 1;
}

#ifndef __ANDROID__
extern "C" int ts_reference_nearby(void* session,float* dst,size_t n){
    if(!session||!dst||n!=72*48)return 0;
    auto* review=static_cast<Session*>(session)->review;
    if(!review||!review->complete)return 0;
    ts09::nearby(review->history,dst);
    return 1;
}
extern "C" int ts_reference_change(void* session,float* dst,size_t count){
    if(!session||!dst||count!=72*36)return 0;
    auto* review=static_cast<Session*>(session)->review;
    if(!review||!review->complete)return 0;
    ts09::localChange(review->history,dst);
    return 1;
}
#endif
