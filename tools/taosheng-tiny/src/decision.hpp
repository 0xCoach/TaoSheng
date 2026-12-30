#pragma once
#include "bridge.h"
#include "parameters.hpp"
#include <algorithm>
#include <cmath>
#include <cstdint>

namespace taocue {
using namespace weights;
inline float limit(float x,float c) {return std::clamp(x,-c,c);}
inline float swish(float x) {return x/(1.f+std::exp(limit(-x,70.f)));}
template<int N> inline float dot(const float* x,const float* y) {
    float value=0.f;
    for(int j=0;j<N;j++)value+=x[j]*y[j];
    return value;
}
template<int In,int Out>
inline float readout(const float* x,const float* w,const float* b,const float* out,const float* last) {
    float val=0;
    for(int j=0;j<Out;j++)val+=swish(dot<In>(x,w+j*In)+b[j])*out[j];
    return val+last[0];
}
template<int N>
inline void normalize(float* a,const float* mu,const float* sd,float edge) {
    for(int j=0;j<N;j++)a[j]=limit((a[j]-mu[j])/sd[j],edge);
}
struct Stat {
    float avg,sd,hi,lo;
    Stat(const float* x,int n,int stride) : avg(0),sd(0),hi(*x),lo(*x) {
        for(int i=0;i<n;i++){
            float y=x[i*stride];avg+=y;
            hi=std::max(hi,y);lo=std::min(lo,y);
        }
        avg/=n;
        for(int i=0;i<n;i++){float y=x[i*stride]-avg;sd+=y*y;}
        sd=std::sqrt(sd/n);
    }
};
inline uint32_t daily(const float* row) {
    constexpr int index[]={0,1,2,3,4,5,6,7,9,10,11,20,21};
    const float* b=row+36;
    const float* v=row+56;
    bool yes[14]{};
    for(int j=0;j<13;j++)yes[j]=row[index[j]]>=event_cut[j];
    yes[0]=(b[0]>=event_cut[0])||(row[0]>=.8f&&b[0]>=.75f);
    yes[5]=b[1]>=event_cut[5];yes[7]=b[2]>=event_cut[7];
    for(int j=0;j<2;j++)yes[4+j]=v[j]>=ambience_cut[j]||(yes[4+j]&&v[j]>=.75f*ambience_cut[j]);
    yes[6]=v[2]>=ambience_cut[2]||(yes[6]&&v[2]>=.12f);
    yes[9]=v[3]>=ambience_cut[3];
    const bool cabin=v[5]>=motion_cut[0];
    const bool stationary=v[6]>=motion_cut[1]&&!cabin&&!yes[4];
    if(cabin&&!yes[4])yes[5]=true;
    if(stationary)yes[5]=false;
    bool both=yes[4]&&yes[5];
    if(both){yes[4]=false;yes[5]=false;}
    yes[13]=both||(!stationary&&v[4]>=ambience_cut[4]&&!yes[4]&&!yes[5]);
    uint32_t tags=0;
    for(int j=0;j<14;j++)if(yes[j])tags|=1u<<j;
    return tags;
}
struct Context {
    const float* data;
    int n;
    float smax=0,mmax=0,tmax=0,fmax=0,device=0;
    int count13=0,count15=0,count35=0,events=0,speech=0;
    bool primary=false,uncertain=false,eligible=false,weak=false,built=false;
    float features[311]{};
    explicit Context(const float* x,int count) : data(x),n(count) {}
    const float* at(int i)const {return data+i*TS_ROW;}
    static float fx(const float* p){return std::max(std::max(p[1],p[2]),std::max(p[7],p[9]));}
    void basic(){
        if(built)return;
        constexpr int index[]={11,13,14,18,19,22,23,0,1,2,3,4,5,6,7,9,10,12,15,20,21};
        for(int j=0;j<21;j++){
            Stat a(data+index[j],n,TS_ROW);
            features[j]=a.avg;features[21+j]=a.sd;
            features[42+j]=a.hi;features[63+j]=std::log(.015f+a.avg);
        }
        built=true;
    }
    bool first() const {
        if(smax<.32f||(mmax<.08f&&tmax<.25f&&fmax<.25f))return false;
        const bool firm=count13>=2||mmax>=.46f||tmax>=.48f||events>=2;
        constexpr int index[]={11,13,14,18,19,22,23,0,12,15,20,21,7,9,4,3,5,6,10};
        float z[6*29],phi[116];
        for(int i=0;i<n;i++){
            const auto* p=at(i);auto* y=z+29*i;
            for(int j=0;j<19;j++)y[j]=p[index[j]];
            float s=p[11],m=p[13],v=p[22],f=fx(p);
            y[19]=s*m;y[20]=s*v;y[21]=m*v;y[22]=m*p[23];y[23]=std::sqrt(m);
            y[24]=f;y[25]=f*v;y[26]=f*s;y[27]=std::sqrt(v*m*s);y[28]=p[23]*v*s;
        }
        for(int j=0;j<29;j++){
            Stat a(z+j,n,29);
            phi[j]=a.avg;phi[j+29]=a.hi;phi[j+58]=a.sd;phi[j+87]=std::log(.025f+a.avg);
        }
        return dot<116>(phi,gate_w)+gate_b[0]>(firm?-2.f:0.f);
    }
    bool plan(){
        for(int i=0;i<n;i++){
            const auto* p=at(i);
            smax=std::max(smax,p[11]);mmax=std::max(mmax,p[13]);
            tmax=std::max(tmax,p[14]);fmax=std::max(fmax,fx(p));
            count13+=p[13]>=.13f;count15+=p[13]>=.15f;count35+=p[13]>=.35f;
            events+=fx(p)>=.38f;speech+=p[11]>.18f;device+=p[22]+p[23];
        }
        device*=.5f/n;weak=count15<2&&tmax<.35f;
        uncertain=n==6&&count35<2&&tmax<.6f;
        eligible=uncertain&&speech>=2&&smax>=.32f;
        primary=first();
        if(primary||!eligible)return primary;
        basic();
        float fast[84];std::copy_n(features,84,fast);normalize<84>(fast,fast_mean,fast_sd,7);
        return readout<84,8>(fast,fast_proj,fast_bias,fast_out,fast_last)>fast_cut[0];
    }
    // Pairwise source decision using only activations and room statistics that already exist.
    bool source(const float* z,const float* u,float score,float backing,bool previous)const{
        constexpr int bins[]={11,13,14,18,19,22,23};
        constexpr int anchors[]={0,1,7,8};
        constexpr int width=sizeof(temporal_b)/sizeof(float);
        static_assert(sizeof(temporal_q)==319*width);
        static_assert(sizeof(temporal_scale)==width*sizeof(float));
        static_assert(sizeof(temporal_out)==width*sizeof(float));
        static_assert(sizeof(temporal_mu)==319*sizeof(float)&&sizeof(temporal_sd)==319*sizeof(float));
        static_assert(sizeof(temporal_rule)==6*sizeof(float));
        float x[319],rows[6][11]{};
        std::copy_n(z,209,x);
        for(int i=0;i<n;i++){
            for(int j=0;j<7;j++)rows[i][j]=at(i)[bins[j]];
            for(int j=0;j<4;j++)rows[i][7+j]=limit(u[4*i+j],7.f);
        }
        float* f=x+209;
        for(int j=0;j<11;j++){
            float series[6];
            for(int i=0;i<n;i++)series[i]=rows[i][j];
            Stat s(series,n,1);
            f[j]=s.avg; f[11+j]=s.sd; f[22+j]=s.hi; f[33+j]=s.lo;
            float diff=0,left=0,right=0;
            for(int i=1;i<n;i++)diff+=std::abs(series[i]-series[i-1]);
            const int half=n/2;
            for(int i=0;i<half;i++){left+=series[i];right+=series[n-half+i];}
            f[44+j]=diff/(n-1); f[55+j]=std::abs(left/half-right/half);
        }
        for(int c=0;c<4;c++){
            const int a=anchors[c];
            for(int j=0;j<11;j++){
                float cov=0;
                for(int i=0;i<n;i++)cov+=(rows[i][j]-f[j])*(rows[i][a]-f[a]);
                f[66+11*c+j]=cov/n;
            }
        }
        normalize<319>(x,temporal_mu,temporal_sd,7.f);
        float y=0;
        for(int i=0;i<width;i++){
            const auto* weights=temporal_q+319*i;
            float v=0;
            for(int j=0;j<319;j++)v+=x[j]*weights[j];
            y+=swish(v*temporal_scale[i]+temporal_b[i])*temporal_out[i];
        }
        const auto* rule=temporal_rule;
        const float level=y+temporal_last[0]+rule[0]*limit(score,4.f)
            +rule[1]*std::clamp(backing-1.5f,-3.f,1.f)+(previous?rule[2]:0.f);
        return level>=rule[n==6?5:4];
    }
    bool suppress_echo(const float* u,const float* co,int32_t* support=nullptr)const{
        if(n!=6)return false;
        static_assert(sizeof(echo_mu)==325*sizeof(float));
        static_assert(sizeof(echo_sd)==325*sizeof(float));
        static_assert(sizeof(echo_w)==325*sizeof(float));
        float features[325],evidence[24];
        for(int i=0;i<24;i++)evidence[i]=limit(u[i],7.f);
        for(int j=0;j<29;j++){
            const bool raw=j<25;
            const float* src=raw?data+11+j:evidence+(j-25);
            Stat feature(src,6,raw?TS_ROW:4);
            features[j]=feature.avg;features[j+29]=feature.sd;
            features[j+58]=feature.hi;features[j+87]=feature.lo;
        }
        std::copy_n(co,209,features+116);
        if(support){
            static_assert(sizeof(room_w)==sizeof(features)&&sizeof(room_mu)==sizeof(features)&&sizeof(room_sd)==sizeof(features));
            float copy[325];std::copy_n(features,325,copy);
            normalize<325>(copy,room_mu,room_sd,6.f);
            const bool bed=!weak||events>=2;
            *support=bed && dot<325>(copy,room_w)+room_bias[0]>=room_cut[0];
        }
        normalize<325>(features,echo_mu,echo_sd,6.f);
        return dot<325>(features,echo_w)+echo_b[0]>echo_cut[0];
    }

    bool classify(const float* channel,const float* co,int32_t* support=nullptr){
        float u[24],z[211],e[4]{};
        for(int i=0;i<n;i++){
            float x[70],inner[16];
            std::copy_n(channel+70*i,70,x);
            normalize<70>(x,chan_mu,chan_sd,10);
            for(int j=0;j<16;j++)inner[j]=swish(at(i)[40+j]+dot<70>(x,chan_w+70*j));
            for(int j=0;j<4;j++){
                float v=dot<16>(inner,evidence_w+16*j)+evidence_b[j];
                u[4*i+j]=v;e[j]+=limit(v,7);
            }
        }
        for(float& v:e)v/=n;
        std::copy_n(co,209,z);
        Stat a(u,n,4);z[209]=a.avg;z[210]=a.sd;
        normalize<211>(z,context_mu+(n-2)*211,context_sd+(n-2)*211,8);
        float ctx=readout<211,80>(z,context_w,context_b,readout_w,readout_b);
        float score=ctx+.35f*limit(e[0],2)+1.5f*(device-.5f)-(weak?.9f:0.f);
        float backing=e[1]+.14f*(e[2]+e[3]);
        if(backing>=temporal_rule[3]&&(n<6||!weak)){
            const bool prior=temporal_rule[2]!=0.f&&fallback(u,co,score,backing);
            return source(z,u,score,backing,prior) && !suppress_echo(u,co,support);
        }
        return fallback(u,co,score,backing) && !suppress_echo(u,co,support);
    }
    bool fallback(float* u,const float* co,float score,float backing){
        bool yes=primary&&smax>=.32f&&backing>=1.5f&&score>=1.5f;
        if((yes&&!weak)||!uncertain||(!eligible&&!yes))return yes;
        basic();
        for(int j=0;j<n*4;j++)u[j]=limit(u[j],9);
        for(int j=0;j<4;j++){
            Stat v(u+j,n,4);
            features[84+j]=v.avg;features[88+j]=v.sd;features[92+j]=v.hi;features[96+j]=v.lo;
        }
        features[100]=limit(score,12);features[101]=limit(backing,12);
        std::copy_n(co,209,features+102);
        normalize<311>(features,fx_mean,fx_sd,7);
        float q=readout<311,20>(features,fx_proj,fx_bias,fx_out,fx_last);
        if(!yes)return q>=fx_cut[0];
        if(q>=fx_veto[0])return true;
        // Only retain an existing decision. All inputs were already computed for this block.
        float confirmation[116];
        for(int j=0;j<24;j++)u[j]=limit(u[j],7);
        for(int j=0;j<29;j++){
            const bool raw=j<25;
            const float* src=raw?data+11+j:u+(j-25);
            Stat feature(src,6,raw?TS_ROW:4);
            confirmation[j]=feature.avg;confirmation[j+29]=feature.sd;
            confirmation[j+58]=feature.hi;confirmation[j+87]=feature.lo;
        }
        normalize<116>(confirmation,corroborate_mean,corroborate_sd,7);
        return dot<116>(confirmation,corroborate_w)+corroborate_b[0]>=corroborate_cut[0];
    }
};
inline void previous_guard(const float* g,float* out){
    float avg[37]{};
    for(int i=0;i<72;i++)for(int j=0;j<37;j++)avg[j]+=g[i*37+j];
    for(float& a:avg)a/=72;
    for(int i=0;i<6;i++){
        const auto* h=g+12*37*i;
        float hi[37],mean[37]{};
        std::copy_n(h,37,hi);
        for(int t=0;t<12;t++)for(int j=0;j<37;j++){
            float a=h[t*37+j];hi[j]=std::max(hi[j],a);mean[j]+=a;
        }
        for(float& a:mean)a/=12;
        float peak=0,sum=0;
        for(int t=0;t<12;t++){
            float x[148];
            for(int j=0;j<37;j++){
                float v=h[t*37+j];x[j]=v;x[37+j]=hi[j]-v;x[74+j]=mean[j];x[111+j]=v-avg[j];
            }
            normalize<148>(x,guard_mu,guard_sd,15);
            float value=readout<148,12>(x,guard_w,guard_b,interrupt_w,interrupt_b);
            if(!t||value>peak)peak=value;
            sum+=value;
        }
        float value=peak+.45f*(sum/12);
        out[i]=value;
    }
}
} // namespace taocue
