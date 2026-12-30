#pragma once
#include "guard.hpp"
namespace ts09 {
// Compare each frame with the reference room response. A weak second source may
// fill quiet spectral notches while neighbouring frames share the new response.
inline void nearby(const History& hist,float* dest){
    constexpr int K=16,T=72,B=108;
    std::fill_n(dest,T*48,0.f);
    for(int b=0;b<B;b++){
        float mean=0,var=0,ref[K]{},sum=0,energy[T];
        for(int t=0;t<T;t++){
            const auto& s=hist.hist[t/12];
            const float e=s.energy[t%12][b];energy[t]=e;
            mean+=e;var+=e*e;
        }
        mean/=T;
        const float norm=1.f/std::sqrt(std::max(.18f,var/T-mean*mean));
        for(int t=0;t<T;t++){
            const auto* z=hist.hist[t/12].z[t%12][b];
            energy[t]=(energy[t]-mean)*norm;
            float w=std::clamp(.8f+energy[t],.05f,2.f);
            for(int k=0;k<K;k++) ref[k]+=w*z[k];
            sum+=w;
        }
        float rr=0,dd=0,curve[K],dip[K];
        for(int j=0;j<K;j++)ref[j]/=sum;
        for(int j=0;j<K;j++){
            rr+=ref[j]*ref[j];
            dip[j]=std::max(-ref[j]-.22f,0.f);
            dd+=dip[j]*dip[j];
            curve[j]=ref[j]-.5f*(ref[std::max(0,j-1)]+ref[std::min(K-1,j+1)]);
        }
        float rscale=1.f/std::sqrt(.55f+rr),dscale=1.f/std::sqrt(.2f+dd);
        float prev[K]{},prevscore=0;
        for(int t=0;t<T;t++){
            const float* z=hist.hist[t/12].z[t%12][b];
            float score=0,fill=0,edge=0,co=0;
            for(int j=0;j<K;j++){
                float x=z[j]-ref[j];
                score-=ref[j]*x;fill+=dip[j]*x;edge-=curve[j]*x;co+=prev[j]*x;
                prev[j]=x;
            }
            score*=rscale;fill*=dscale;edge*=rscale;
            float e=energy[t],w=std::clamp(e+.55f,0.f,1.5f),a=std::max(0.f,score-.55f);
            auto* f=dest+t*48+(b<26?0:b<66?16:32);
            f[0]+=score;f[1]+=score*w;f[2]+=a*a;f[3]+=a*a*w;
            f[4]+=fill;f[5]+=fill*w;f[6]+=edge;f[7]+=edge*w;
            f[8]+=co;f[9]+=co*w;f[10]+=score*prevscore;f[11]+=std::min(score,prevscore)*co;
            f[12]+=a*co;f[13]+=a*std::max(0.f,prevscore-.55f);
            f[14]+=a*std::max(0.f,rr-1.f);f[15]+=e*std::max(0.f,rr-1.f);
            prevscore=score;
        }
    }
}
}
