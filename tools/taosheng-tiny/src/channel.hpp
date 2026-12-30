#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>

// Mono 16 kHz, three-second windows. An instance belongs to one analysis thread.
// Hann spectra are reduced in place. No PCM or file handles are retained on exit.
namespace ts09 {
using V4 = float __attribute__((vector_size(16)));
struct Z4 { V4 r,i; };
struct Acc {
    double sum{}, sq{};
    int n{};
    void add(float x){ sum+=x; sq+=double(x)*x; ++n; }
    float mean() const { return float(sum/n); }
    float sd() const { double m=sum/n; return float(std::sqrt(std::max(0.,sq/n-m*m))); }
    void put(float* p) const { p[0]=mean();p[1]=sd(); }
};
template<int N> struct Analyzer {
    static_assert(N==2048||N==4096);
    static constexpr int K=N/2, Width=N/256, Bands=108, Bins=Width*Bands, Frames=48000/N;
    int reverse[K]; float hann[N],co[K],si[K];
    Z4 fft[K];float power[Frames+1][Bins];
    Analyzer() {
        constexpr double pi=3.14159265358979323846;
        for(int i=0;i<N;i++) hann[i]=float((.5-.5*std::cos(2*pi*i/(N-1)))/32768.);
        for(int i=0;i<K;i++){
            int j=i,k=0;
            for(int len=1;len<K;len*=2) { k=2*k+(j&1); j>>=1; }
            reverse[i]=k;
            co[i]=float(std::cos(2*pi*i/N));si[i]=float(-std::sin(2*pi*i/N));
        }
    }
    int spectra(const int16_t* pcm,int n) {
        const int L=std::max(16000,n)/N;
        // Use the spare SIMD lane to cover [43904,48000). The first eleven
        // profiles match the context classifier; the twelfth is for overlap evidence.
        const int extra=(N==4096 && n==48000)?1:0;
        for(int t=0;t<L;t+=4) {
            for(int j=0;j<K;j++){
                const int u=2*j;
                V4 even{},odd{};
                for(int l=0;l<4;l++){
                    const int ix=((extra && t+l==L)? n-N:(t+l)*N)+u;
                    if(ix<n) even[l]=float(pcm[ix]);
                    if(ix+1<n) odd[l]=float(pcm[ix+1]);
                }
                fft[reverse[j]]={even*hann[u],odd*hann[u+1]};
            }
            for(int half=1;half<K;half*=2){
                for(int b=0;b<K;b+=2*half){
                    for(int j=0;j<half;j++){
                        int u=b+j,v=u+half,k=j*(K/half);
                        V4 x=fft[v].r*co[k]-fft[v].i*si[k];
                        V4 y=fft[v].i*co[k]+fft[v].r*si[k];
                        fft[v]={fft[u].r-x,fft[u].i-y};
                        fft[u]={fft[u].r+x,fft[u].i+y};
                    }
                }
            }
            for(int j=0;j<Bins;j++){
                int k=j+N/64;
                auto a=fft[k],b=fft[K-k];
                V4 u=a.i+b.i,v=b.r-a.r;
                V4 re=a.r+b.r+co[k]*u-si[k]*v;
                V4 im=a.i-b.i+si[k]*u+co[k]*v;
                V4 p=(re*re+im*im)*.25f;
                for(int l=0;l<4&&t+l<L+extra;l++)power[t+l][j]=p[l];
            }
        }
        return L;
    }
    void describe(int L,float* out){
        constexpr int W=Width;
        float col[Bins]{};
        double total=0;
        for(int t=0;t<L;t++)for(int j=0;j<Bins;j++)col[j]+=power[t][j];
        for(int j=0;j<Bins;j++)total+=col[j];
        const float fixed=float(total/(L*Bins)*1.e-6+1.e-10);
        for(int t=0;t<L;t++)for(int j=0;j<Bins;j++)
            power[t][j]=std::log(power[t][j]+col[j]*(.01f/L)+fixed);
        Acc global[12]{}, detail[6][3]{}, frame[5][Frames]{};
        for(int b=0;b<Bands;b++){
            float y[Frames][W],z[Frames][W],a[Frames];
            float mean[W]{},meanZ[W]{},weighted[W]{},positive[W]{},negative[W]{};
            float alpha[Frames]{},np=.001f,nm=.001f;
            Acc av,e;
            for(int t=0;t<L;t++){
                float u=0;
                for(int j=0;j<W;j++)u+=power[t][b*W+j];
                u/=W;a[t]=u;av.add(u);
                float v=0;
                for(int j=0;j<W;j++){
                    float r=power[t][b*W+j]-u;
                    y[t][j]=r;v+=r*r;mean[j]+=r;
                }
                v/=W;e.add(v);
                float inv=1.f/std::sqrt(v+.15f);
                for(int j=0;j<W;j++){z[t][j]=y[t][j]*inv;meanZ[j]+=z[t][j];}
                frame[3][t].add(u);frame[4][t].add(v);
            }
            Acc sig;
            for(int t=0;t<L;t++){
                const float slope=a[t]-av.mean();
                const float hp=std::max(0.f,slope+.25f),lp=std::max(0.f,.25f-slope);
                sig.add(std::clamp(slope,-1.f,1.f));
                alpha[t]=std::clamp(.33f*slope,-1.f,1.f);np+=hp;nm+=lp;
                for(int j=0;j<W;j++){
                    weighted[j]+=y[t][j]*alpha[t];
                    positive[j]+=hp*z[t][j];negative[j]+=lp*z[t][j];
                }
            }
            float amp=0, mag=0, strength=0, diff=0, corr=0;
            for(int j=0;j<W;j++){
                float m=mean[j]/L,mz=meanZ[j]/L,c=weighted[j]/L;
                float v=0,step=0,dd=0;
                for(int t=0;t<L;t++){
                    const float q=y[t][j]-m;v+=q*q;
                    if(t) step+=std::abs(y[t][j]-y[t-1][j]);
                    dd+=z[t][j]*(std::clamp(a[t]-av.mean(),-1.f,1.f)-sig.mean());
                }
                dd/=L;v=std::sqrt(v/L);
                global[0].add(m*m);global[1].add(v);global[2].add(v*v);global[3].add(m*v);
                global[4].add(c*c);global[5].add(m*c);
                if(j) global[6].add(std::abs(m-mean[j-1]/L));
                global[7].add(step/(L-1));
                mag+=std::abs(c);amp+=m*m;strength+=mz*mz;diff+=dd*dd;
                corr+=positive[j]/np*negative[j]/nm;
            }
            global[8].add(e.mean());global[9].add(e.sd());global[10].add(amp/W);global[11].add(mag/W);
            Acc lag;
            for(int t=0;t<L;t++){
                float word=0,change=0;
                for(int j=0;j<W;j++){
                    word+=z[t][j]*meanZ[j];
                    if(t)change+=z[t][j]*z[t-1][j];
                }
                frame[0][t].add(word/(L*W));
                if(t){frame[2][t-1].add(change/W);lag.add(change/W);}
            }
            const int part=b/(Bands/3);
            detail[0][part].add(strength/W);detail[1][part].add(amp/W);
            detail[2][part].add(lag.mean());detail[3][part].add(diff/W);
            detail[4][part].add(corr/W);detail[5][part].add(av.sd());
        }
        for(int k=0;k<12;k++)global[k].put(out+2*k);
        for(int k=0;k<6;k++)for(int j=0;j<3;j++)detail[k][j].put(out+24+6*k+2*j);
        for(int k=0;k<5;k++){
            Acc acc;float lo=std::numeric_limits<float>::max(),hi=-lo;
            for(int t=0;t<L-(k==2);t++){
                float x=k==1?frame[0][t].sd():frame[k][t].mean();
                lo=std::min(lo,x);hi=std::max(hi,x);acc.add(x);
            }
            out[60+2*k]=acc.sd();out[61+2*k]=hi-lo;
        }
    }
    bool run(const int16_t* pcm,int n,float* out){
        if(!pcm||!out||n<1||n>48000)return false;
        int frames=spectra(pcm,n);describe(frames,out);
        for(int j=0;j<70;j++)if(!std::isfinite(out[j]))return false;
        return true;
    }
};
}
