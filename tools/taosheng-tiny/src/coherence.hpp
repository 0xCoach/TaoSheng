#pragma once
#include "guard.hpp"
namespace ts09 {
// Reuses normalized frame profiles. At most six complete three-second windows.
struct Coherence {
    static constexpr int K=16, B=108, T=66;
    alignas(16) float dev[T][B][K];
    float weight[T][B], upper[T], lower[T], matrix[4][T][T];
    struct Summary : Acc {
        float lo=1.e30f,hi=-1.e30f;
        void push(float x){ add(x); lo=std::min(lo,x);hi=std::max(hi,x); }
        void put3(float* p)const{p[0]=sd();p[1]=hi;p[2]=lo;}
    };
    struct Across {
        Acc all,part[3];
        void add(int b,float x){all.add(x);part[b/36].add(x);}
        void put(float* p)const{for(int j=0;j<3;j++)p[j]=part[j].mean();p[3]=all.sd();p[4]=all.mean();}
    };
    static float dot(const float* x,const float* y,int len) {
        V4 a{},b{},c{},d{};
        for(int k=0;k<len;k+=16){
            V4 x0,x1,x2,x3,y0,y1,y2,y3;
            std::memcpy(&x0,x+k,16);std::memcpy(&x1,x+k+4,16);
            std::memcpy(&x2,x+k+8,16);std::memcpy(&x3,x+k+12,16);
            std::memcpy(&y0,y+k,16);std::memcpy(&y1,y+k+4,16);
            std::memcpy(&y2,y+k+8,16);std::memcpy(&y3,y+k+12,16);
            a+=x0*y0;b+=x1*y1;c+=x2*y2;d+=x3*y3;
        }
        V4 s=(a+b)+(c+d);
        return (s[0]+s[1])+(s[2]+s[3]);
    }
    static void gramPair(const float* x,const float* y,const float* z,float* out){
        V4 a[4]{},b[4]{};
        for(int k=0;k<36*K;k+=K){
            for(int j=0;j<4;j++){
                V4 u,v,w;
                const int t=k+4*j;
                std::memcpy(&u,x+t,16);std::memcpy(&v,y+t,16);std::memcpy(&w,z+t,16);
                a[j]+=u*v;b[j]+=u*w;
            }
        }
        auto reduce=[](const V4* x){
            V4 s=(x[0]+x[1])+(x[2]+x[3]);
            return ((s[0]+s[1])+(s[2]+s[3]))/(36*K);
        };
        out[0]=reduce(a);out[1]=reduce(b);
    }
    static void normalize(float* a,int L){
        Acc m;
        for(int i=0;i<L;i++)m.add(a[i]);
        float v=m.mean(),s=1.f/(m.sd()+.0001f);
        for(int i=0;i<L;i++)a[i]=(a[i]-v)*s;
    }
    bool compute(const History& hist,int count,float* out) {
        if(count<2||count>6||!out)return false;
        int L=count*11;Across desc[25]{};
        std::fill(lower,lower+L,0.f);std::fill(upper,upper+L,0.f);
        float mean[B][K]{};
        for(int t=0;t<L;t++){
            const auto& a=hist.hist[t/11];int u=t%11;
            for(int b=0;b<B;b++){
                weight[t][b]=a.energy[u][b];
                for(int j=0;j<K;j++)mean[b][j]+=a.z[u][b][j];
            }
        }
        for(int b=0;b<B;b++){
            Acc amp,dist,change,mag;
            for(int t=0;t<L;t++)amp.add(weight[t][b]);
            float center=amp.mean(),scale=std::max(.10f,amp.sd());
            auto* z=mean[b];
            for(int j=0;j<K;j++)z[j]/=L;
            float r=dot(z,z,K)/K;
            for(int t=0;t<L;t++){
                auto* x=hist.hist[t/11].z[t%11][b];
                auto* y=dev[t][b];
                for(int j=0;j<K;j++)y[j]=x[j]-z[j];
                float v=weight[t][b]=(weight[t][b]-center)/scale;
                if(b<40)lower[t]+=v/40;
                if(b>=45)upper[t]+=v/63;
                dist.add(std::sqrt(dot(y,y,K)/K));
                float d=dot(y,z,K)/K;change.add(d);mag.add(std::abs(d));
            }
            desc[0].add(b,r);desc[1].add(b,scale);desc[2].add(b,dist.sd());desc[3].add(b,mag.mean());desc[4].add(b,change.sd()/std::sqrt(r+.02f));
        }
        normalize(lower,L);normalize(upper,L);
        for(int i=0;i<L;i++)upper[i]-=lower[i];
        normalize(lower,L);normalize(upper,L);
        for(int b=0;b<B;b++){
            float* m=mean[b];float r=dot(m,m,K)/K;
            float a[2][T];
            for(int t=0;t<L;t++){a[0][t]=weight[t][b];a[1][t]=std::clamp(a[0][t],-.6f,.6f);}
            normalize(a[0],L);normalize(a[1],L);
            const float* w[4]={a[0],a[1],lower,upper};
            for(int k=0;k<4;k++){
                float q[K]{};
                for(int i=0;i<L;i++)for(int j=0;j<K;j++)q[j]+=dev[i][b][j]*w[k][i];
                float e=dot(q,q,K)/(K*L*L),u=dot(q,m,K)/(K*L);auto* dst=desc+5+5*k;
                dst[0].add(b,e);dst[1].add(b,e/(1.05f-r));dst[2].add(b,u);dst[3].add(b,u/std::sqrt(r+.015f));dst[4].add(b,std::abs(u));
            }
        }
        for(int k=0;k<25;k++)desc[k].put(out+5*k);
        for(int i=0;i<L;i++){
            int j=i;
            for(;j+1<L;j+=2){
                float total[2]{};
                for(int c=0;c<3;c++){
                    float q[2];
                    gramPair(dev[i][c*36],dev[j][c*36],dev[j+1][c*36],q);
                    for(int p=0;p<2;p++){
                        matrix[c+1][i][j+p]=matrix[c+1][j+p][i]=q[p];
                        total[p]+=q[p];
                    }
                }
                for(int p=0;p<2;p++)matrix[0][i][j+p]=matrix[0][j+p][i]=total[p]/3;
            }
            if(j==L)continue;
            float total=0;
            for(int c=0;c<3;c++){
                float q=dot(dev[i][c*36],dev[j][c*36],36*K)/(36*K);
                matrix[c+1][i][j]=matrix[c+1][j][i]=q;total+=q;
            }
            matrix[0][i][j]=matrix[0][j][i]=total/3;
        }
        for(int k=0;k<4;k++){
            auto* h=matrix[k];float* dst=out+125+k*21;
            Summary diag,raw,normalized,w;
            for(int i=0;i<L;i++){
                diag.push(h[i][i]);
                for(int j=i+2;j<L;j++){
                    float q=h[i][j];raw.push(q);
                    normalized.push(q/(.1f+std::sqrt(std::max(0.f,h[i][i]*h[j][j]))));
                }
            }
            for(int i=0;i<L;i++)h[i][i]=0;
            double tr=0,ss=0;
            for(int i=0;i<L;i++){
                // h is symmetric. Each lane still accumulates in t order.
                alignas(16) float row[T]{};
                // Keep the vectorized products rounded before the ordered reduction.
                for(int t=0;t<(L&~3);t+=4){
                    alignas(16) float prod[4][T];
                    for(int k=0;k<4;++k){
                        const float scale=h[i][t+k];
                        for(int j=i;j<L;j++)prod[k][j]=scale*h[t+k][j];
                    }
                    for(int j=i;j<L;j++)row[j]=(((row[j]+prod[0][j])+prod[1][j])+prod[2][j])+prod[3][j];
                }
                for(int j=i;j<L;j++){
                    float u=row[j];
                    for(int t=L&~3;t<L;t++)u+=h[i][t]*h[j][t];
                    if(i==j){tr+=u;w.push(u/L);}
                    ss+=double(u)*u*(i==j?1:2);
                }
            }
            dst[0]=diag.mean();dst[1]=diag.sd();dst[2]=diag.lo;dst[3]=diag.hi;
            dst[4]=float(tr/L);dst[5]=float((ss/L)/((tr/L)*(tr/L)+.00001));
            normalized.put3(dst+6);raw.put3(dst+9);
            const int lags[3]={1,2,5};
            for(int j=0;j<3;j++){Acc a;for(int i=0;i<L-lags[j];i++)a.add(h[i][i+lags[j]]);a.put(dst+12+2*j);}
            w.put3(dst+18);
        }
        for(int i=0;i<209;i++)if(!std::isfinite(out[i]))return false;
        return true;
    }
};
}
