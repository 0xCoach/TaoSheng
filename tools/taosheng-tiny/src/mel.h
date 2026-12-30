#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

// 16 kHz 单声道，和训练一致的去直流、归一化、两倍重复采样及预加重。
// 沿时间轴四帧并行，每帧的偶奇采样打包做一次 512 点复 FFT。
namespace tiny {
using Vec = float __attribute__((vector_size(16)));
struct Complex { Vec r, i; };
constexpr int Max = 48000;
struct Plan {
    int reverse[512];
    float win[1024]{}, real[512], imag[512];
    struct Band { int start, count, offset; } bands[128];
    // The model uses 948 nonzero entries, all in contiguous bands.
    // Accept up to 2048 weights; never copy arbitrary sparse indices from an untrusted input.
    static constexpr int Limit=2048;
    float sparse[Limit];
    bool valid=true;
    explicit Plan(const float* filters) {
        constexpr double pi = 3.14159265358979323846;
        for (int i=0;i<800;i++) win[i+112] = float(.5-.5*std::cos(2*pi*i/799));
        for (int i=0;i<512;i++) {
            int j=i, k=0;
            for (int b=0;b<9;b++,j>>=1) k=2*k+(j&1);
            reverse[i]=k;
            real[i]=float(std::cos(pi*i/512));
            imag[i]=float(-std::sin(pi*i/512));
        }
        int used=0;
        for (auto& b: bands) {
            int lo=0,hi=512;
            while (lo<hi && filters[lo]==0) ++lo;
            while (lo<hi && filters[hi-1]==0) --hi;
            if (hi-lo>Limit-used) { valid=false; return; }
            b={lo,hi-lo,used};
            if (hi>lo) std::memcpy(sparse+used,filters+lo,sizeof(float)*(hi-lo));
            used+=hi-lo;
            filters+=512;
        }
    }

    inline void butterfly(Complex& a, Complex& b, int k) const {
        Vec x=b.r*real[k]-b.i*imag[k];
        Vec z=b.i*real[k]+b.r*imag[k];
        b={a.r-x,a.i-z};
        a={a.r+x,a.i+z};
    }

    template<int half> inline void stages(Complex* a) const {
        // Retain both radix-2 passes in registers, preserving butterfly order.
        if constexpr(half<256) {
            for(int base=0;base<512;base+=4*half){
                for(int j=0;j<half;j++){
                    int u=base+j, k=j*(512/half);
                    Complex p=a[u],q=a[u+half],r=a[u+2*half],s=a[u+3*half];
                    butterfly(p,q,k);
                    butterfly(r,s,k);
                    butterfly(p,r,k/2);
                    butterfly(q,s,k/2+256);
                    a[u]=p;a[u+half]=q;a[u+2*half]=r;a[u+3*half]=s;
                }
            }
            stages<half*4>(a);
        }
    }

    void transform(const float* y, float* out, int frames) const {
        Complex a[512];
        Vec power[512];
        for (int t=0;t<frames;t+=4) {
            const float* p=y+t*320;
            // Fuse the first butterfly with windowing. The Hann weights outside
            // [112,912) are exactly zero, and the first twiddle is 1 + 0i.
            auto window=[&](int i) -> Complex {
                Vec even={p[i],p[i+320],p[i+640],p[i+960]};
                Vec odd={p[i+1],p[i+321],p[i+641],p[i+961]};
                return {even*win[i],odd*win[i+1]};
            };
            for(int j=0;j<128;j++){
                const Complex u=j<56?Complex{}:window(j*2);
                const Complex v=window(j*2+512);
                const Complex w=window(j*2+256);
                const Complex z=j>=72?Complex{}:window(j*2+768);
                int k=reverse[j];
                Complex a0={u.r+v.r,u.i+v.i},a1={u.r-v.r,u.i-v.i};
                Complex a2={w.r+z.r,w.i+z.i},a3={w.r-z.r,w.i-z.i};
                Vec x=a3.r*real[256]-a3.i*imag[256];
                Vec y1=a3.i*real[256]+a3.r*imag[256];
                a[k]={a0.r+a2.r,a0.i+a2.i};
                a[k+1]={a1.r+x,a1.i+y1};
                a[k+2]={a0.r-a2.r,a0.i-a2.i};
                a[k+3]={a1.r-x,a1.i-y1};
            }
            stages<4>(a);
            auto get_power=[&](int k,Complex x,Complex z) {
                Vec u=x.i+z.i, v=z.r-x.r;
                Vec r=x.r+z.r+real[k]*u-imag[k]*v;
                Vec i=x.i-z.i+imag[k]*u+real[k]*v;
                power[k]=(r*r+i*i)*.25f;
            };
            auto last=[&](int k) {
                butterfly(a[k],a[k+256],2*k);
            };
            last(0);
            last(128);
            get_power(0,a[0],a[0]);
            get_power(256,a[256],a[256]);
            get_power(128,a[128],a[384]);
            get_power(384,a[384],a[128]);
            for(int k=1;k<128;k++){
                Complex x=a[k],y=a[256+k],z=a[256-k],w=a[512-k];
                butterfly(x,y,2*k);
                butterfly(z,w,512-2*k);
                get_power(k,x,w);
                get_power(512-k,w,x);
                get_power(256+k,y,z);
                get_power(256-k,z,y);
            }
            Vec acc[128];
            for (int j=0;j<128;j++) {
                const auto& b=bands[j];
                Vec sum{};
                for (int i=0;i<b.count;i++) sum+=power[b.start+i]*sparse[b.offset+i];
                acc[j]=sum+.00001f;
            }
            const int valid=std::min(4,frames-t);
            for(int j=0;j<128;j++){
                Vec f=acc[j];
                Vec v={std::log(f[0]),std::log(f[1]),std::log(f[2]),std::log(f[3])};
                v=(v+4.5f)*.2f;
                if(valid==4)std::memcpy(out+j*frames+t,&v,16);
                else for(int l=0;l<valid;l++)out[j*frames+t+l]=v[l];
            }
        }
    }
};
struct Scratch {
    float y[2*Max+2048];
    void prepare(const int16_t* pcm,int count) {
        int64_t total=0, squares=0;
        for (int i=0;i<count;i++) {
            int v=pcm[i];
            total+=v;
            squares+=v*v;
        }
        double mean=double(total)/count;
        float scale=float(.055/std::sqrt(double(squares)/count-mean*mean+1.e-8*32768*32768));
        float prev=0;
        for (int i=0;i<count;i++) {
            float s=std::clamp((pcm[i]-float(mean))*scale,-1.f,1.f);
            if (i) y[511+i*2]=s-.97f*prev;
            y[512+i*2]=s-.97f*s;
            prev=s;
        }
        // 不足一秒的尾音在归一化后补零，与训练样本的顺序一致。
        if (count<16000) {
            y[511+count*2]=-.97f*prev;
            std::fill(y+512+count*2, y+512+32000, 0.f);
        }
        int n=2*std::max(16000,count)-1;
        for (int j=0;j<512;j++) {
            y[511-j]=y[513+j];
            y[n+512+j]=y[n+510-j];
        }
        // 不足四帧的末组仅写有效帧。
        std::fill_n(y+n+1024,960,0.f);
    }
};
}
