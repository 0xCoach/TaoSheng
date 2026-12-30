#pragma once
#include "guard.hpp"
namespace ts09 {
// 72 frames x 36 measurements. Only runs after a positive media decision.
// Compare each spectral profile to the long-term response in that frequency band.
inline void localChange(const History& h,float* out) {
    constexpr int T=72,B=108,K=16;
    float moments[T][36]{};
    for(int b=0;b<B;b++){
        float v[K]{},energy=0,ee=0;
        for(int t=0;t<T;t++){
            const auto& s=h.hist[t/12];
            float e=s.energy[t%12][b];
            energy+=e;ee+=e*e;
            for(int j=0;j<K;j++)v[j]+=s.z[t%12][b][j];
        }
        float p=0;
        for(float& q:v){q/=T;p+=q*q;}
        p/=K;energy/=T;
        float scale=1.f/std::sqrt(std::max(.15f,ee/T-energy*energy));
        float r[T],e[T],sq=0,co=0;
        for(int t=0;t<T;t++){
            const auto& s=h.hist[t/12];
            const float* z=s.z[t%12][b];
            float a=0;
            for(int j=0;j<K;j++)a+=v[j]*z[j];
            r[t]=a/K-p;
            e[t]=(s.energy[t%12][b]-energy)*scale;
            sq+=r[t]*r[t];co+=r[t]*e[t];
        }
        float inv=1.f/std::sqrt(sq/T+.0001f);
        float slope=std::clamp(co*inv/T,-.85f,.85f);
        for(int t=0;t<T;t++){
            float* f=moments[t]+12*(b<26?0:b<66?1:2);
            float w=e[t],q=r[t]*inv;
            float d=q-slope*w;
            float a=std::clamp(w+.25f,0.f,2.f);
            float z=std::min(d,0.f);
            f[0]+=d;f[1]+=a*d;f[2]+=z*z;f[3]+=a*z*z;
            f[4]+=d*p;f[5]+=w*d;f[6]+=w*w;f[7]+=a*std::max(-q,0.f);
            f[8]+=slope;f[9]+=p;
            f[10]+=z*(w>0.f);f[11]+=d*d;
        }
    }
    for(int t=0;t<T;t++)std::copy_n(moments[t],36,out+t*36);
}
}
