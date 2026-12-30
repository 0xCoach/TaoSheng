#pragma once
#include "channel.hpp"
namespace ts09 {
// One high-resolution power spectrum serves both the source model and voice guard.
// History is local to a file. Only run the guard on groups with sufficient source evidence.
struct Snapshot {
    static constexpr int F=12, B=108, W=16;
    float z[F][B][W], energy[F][B], level[F];
    void take(const Analyzer<4096>& a,const int16_t* pcm){
        for(int i=0;i<F;i++){
            int64_t sq=0;
            const int start=std::min(i*4096,48000-4096);
            for(int j=start;j<start+4096;j++){int x=pcm[j];sq+=x*x;}
            level[i]=std::log(1.f+float(std::sqrt(sq/4096.)));
            for(int b=0;b<B;b++){
                const float* p=a.power[i]+b*W;
                float sum=0.f;for(int j=0;j<W;j++)sum+=p[j];
                float offset=.002f*sum/W+1.e-12f;
                float avg=0;
                for(int j=0;j<W;j++){float y=std::log(p[j]+offset);z[i][b][j]=y;avg+=y;}
                avg/=W;energy[i][b]=avg;
                float power=0;
                for(int j=0;j<W;j++){z[i][b][j]-=avg;power+=z[i][b][j]*z[i][b][j];}
                float k=1.f/std::sqrt(power/W+.1f);
                for(int j=0;j<W;j++)z[i][b][j]*=k;
            }
        }
    }
};
struct History {
    static constexpr int F=12,B=108,W=16,H=6,Dim=37;
    struct Mean {
        float z[B][W],energy[B],e2[B],level;
        void add(const Snapshot& v){
            for(int i=0;i<F;i++){
                level+=v.level[i];
                for(int b=0;b<B;b++){
                    const float e=v.energy[i][b];
                    energy[b]+=e;e2[b]+=e*e;
                    for(int j=0;j<W;j++)z[b][j]+=v.z[i][b][j];
                }
            }
        }
    };
    Snapshot hist[H];
    Mean all{},one{};
    bool observe(int k,const int16_t* p,int n,Analyzer<4096>& a){
        if(k<0||k>=H||n!=48000||!p)return false;
        if(a.spectra(p,n)!=F-1)return false;
        hist[k].take(a,p);return true;
    }
    // One 0.256s frame yields four sets of nine summaries plus relative loudness.
    bool describe(int count,float* dest){
        if(count<2||count>H||!dest)return false;
        all={};
        for(int c=0;c<count;c++)all.add(hist[c]);
        float q=1.f/((count-1)*F);
        for(int c=0;c<count;c++){
            const auto& v=hist[c];
            one={};one.add(v);
            for(int i=0;i<F;i++){
                float sums[4][9]{};
                for(int b=0;b<B;b++){
                    float r2=0,score=0,deep=0;
                    for(int j=0;j<W;j++){
                        float ref=(all.z[b][j]-one.z[b][j])*q;
                        float t=v.z[i][b][j];
                        r2+=ref*ref;score+=ref*t;
                        float neg=std::clamp(ref,-1.25f,0.f);deep+=neg*neg*(t-ref);
                    }
                    r2/=W;score/=W;deep/=W;
                    float drift=score-r2;
                    float e=(all.energy[b]-one.energy[b])*q;
                    float sigma=std::sqrt(std::max(.18f,(all.e2[b]-one.e2[b])*q-e*e));
                    float d=v.energy[i][b]-e;
                    float u=d/sigma,m=std::clamp(u,0.f,4.f);
                    auto* a=sums[b<26?1:b<66?2:3];
                    a[0]+=drift;a[1]+=r2;a[2]+=deep;a[3]+=drift*m;a[4]+=deep*m;
                    a[5]+=u;a[6]+=m;a[7]+=d;a[8]+=drift*r2;
                }
                for(int j=0;j<9;j++)sums[0][j]=sums[1][j]+sums[2][j]+sums[3][j];
                const int size[4]={B,26,40,42};
                for(int r=0;r<4;r++){
                    const float* a=sums[r];int k=size[r];
                    *dest++=a[0]/k;*dest++=(a[0]+a[1])/(a[1]+k*.02f);*dest++=a[2]/k;
                    *dest++=a[3]/(a[6]+k*.18f);*dest++=a[4]/(a[6]+k*.18f);
                    *dest++=a[5]/k;*dest++=a[6]/k;*dest++=a[7]/k;*dest++=a[8]/(a[1]+k*.02f);
                }
                *dest++=v.level[i]-(all.level-one.level)*q;
            }
        }
        return true;
    }
};
}
