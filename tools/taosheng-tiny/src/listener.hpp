#pragma once
#include "local.hpp"
namespace taocue {
// The packer transposes these two matrices. Adjacent outputs share the same input,
// allowing ARM vector instructions with no change to each output's summation order.
template<int In,int Out> inline void block_layer(const float* input,const float* w,const float* b,float* dest){
    float value[Out]{};
    for(int j=0;j<In;j++){
        const float x=input[j];const float* row=w+j*Out;
        for(int a=0;a<Out;a++)value[a]+=x*row[a];
    }
    for(int a=0;a<Out;a++)dest[a]=swish(value[a]+b[a]);
}
// Full blocks already received a positive media hint. No additional FFT or encoder pass.
inline int listener(const float* guard, const float* change,int32_t* focus=nullptr,float* margin=nullptr,int* candidate=nullptr){
    constexpr int F=int(voice_bins[0]);
    constexpr int A=sizeof(voice_b)/sizeof(float),B=sizeof(voice_bias)/sizeof(float);
    static_assert(F==37||F==73);
    static_assert(A>0&&A<=32&&B>0&&B<=24);
    static_assert(sizeof(voice_w)==2*F*A*sizeof(float));
    static_assert(sizeof(voice_conv)==3*A*B*sizeof(float));
    static_assert(sizeof(voice_out)==B*sizeof(float));
    static_assert(sizeof(voice_mu)==2*F*sizeof(float)&&sizeof(voice_sd)==2*F*sizeof(float));
    static_assert(sizeof(voice_rule)==2*sizeof(float));
    float avg[F]{},state[72][A];
    auto at=[&](int t,int j){return j<37?guard[37*t+j]:change[36*t+j-37];};
    for(int t=0;t<72;t++)for(int j=0;j<F;j++)avg[j]+=at(t,j);
    for(float& v:avg)v/=72;
    for(int t=0;t<72;t++){
        float x[F*2];
        for(int j=0;j<F;j++){
            x[j]=at(t,j);x[F+j]=x[j]-avg[j];
        }
        normalize<F*2>(x,voice_mu,voice_sd,10);
        block_layer<2*F,A>(x,voice_w,voice_b,state[t]);
    }
    float prior[6]{};
    if constexpr(voice_rule[0]!=0.f)previous_guard(guard,prior);
    int ix=-1;
    float best=0;
    for(int i=0;i<6;i++){
        float sum=0,peak=0;
        int frame=0;
        for(int j=0;j<12;j++){
            float f[A*3];int t=i*12+j;
            std::copy_n(state[t],A,f);
            for(int d=1;d<=2;d++){
                const auto* lo=state[std::max(0,t-d)];
                const auto* hi=state[std::min(71,t+d)];
                for(int a=0;a<A;a++)f[d*A+a]=.5f*(lo[a]+hi[a]);
            }
            float o[B];block_layer<A*3,B>(f,voice_conv,voice_bias,o);
            float y=dot<B>(o,voice_out)+voice_last[0];
            if(!j||y>peak){peak=y;frame=j;}
            sum+=y;
        }
        float s=peak+voice_mean[0]*(sum/12)+voice_rule[0]*prior[i]-voice_rule[1];
        if(margin&&(!i||s>*margin)){
            *margin=s;
            if(candidate)*candidate=i*TS_WINDOW+std::min(frame*4096,TS_WINDOW-4096)+2048;
        }
        if(s>=0&&(ix<0||s>best)){
            ix=i;best=s;
            // The last 4096 samples overlap the previous frame. Match Snapshot::take.
            if(focus)*focus=i*TS_WINDOW+std::min(frame*4096,TS_WINDOW-4096)+2048;
        }
    }
    return ix;
}

inline int rescue(const float* guard,const float* change,const float* extra,float margin,int32_t* focus){
    constexpr int F=int(quiet_bins[0]);
    constexpr int A=sizeof(quiet_b)/sizeof(float),B=sizeof(quiet_bias)/sizeof(float);
    static_assert(F==121);
    static_assert(A>0&&A<=32&&B>0&&B<=24);
    static_assert(sizeof(quiet_w)==2*F*A*sizeof(float));
    static_assert(sizeof(quiet_conv)==3*A*B*sizeof(float));
    static_assert(sizeof(quiet_out)==B*sizeof(float));
    static_assert(sizeof(quiet_mu)==2*F*sizeof(float)&&sizeof(quiet_sd)==2*F*sizeof(float));
    static_assert(sizeof(quiet_rule)==2*sizeof(float));
    float avg[F]{},state[72][A];
    auto at=[&](int t,int j){return j<37?guard[37*t+j]:(j<73?change[36*t+j-37]:extra[48*t+j-73]);};
    for(int t=0;t<72;t++)for(int j=0;j<F;j++)avg[j]+=at(t,j);
    for(float& v:avg)v/=72;
    float scale[F]{};
    if constexpr(quiet_adapt[0]>0.f){
        for(int t=0;t<72;t++)for(int j=0;j<F;j++){
            float d=limit((at(t,j)-avg[j]-quiet_mu[F+j])/quiet_sd[F+j],10.f);
            scale[j]+=d*d;
        }
        for(float& v:scale)v=1.f/std::sqrt(quiet_adapt[0]+v/72);
    }
    for(int t=0;t<72;t++){
        float x[F*2];
        for(int j=0;j<F;j++){
            x[j]=at(t,j);x[F+j]=x[j]-avg[j];
        }
        normalize<F*2>(x,quiet_mu,quiet_sd,10);
        if constexpr(quiet_adapt[0]>0.f)for(int j=0;j<F;j++)x[F+j]*=scale[j];
        block_layer<2*F,A>(x,quiet_w,quiet_b,state[t]);
    }
    int ix=-1;
    float best=0;
    for(int i=0;i<6;i++){
        float sum=0,peak=0;
        int frame=0;
        for(int j=0;j<12;j++){
            float f[A*3];int t=i*12+j;
            std::copy_n(state[t],A,f);
            for(int d=1;d<=2;d++){
                const auto* lo=state[std::max(0,t-d)];
                const auto* hi=state[std::min(71,t+d)];
                for(int a=0;a<A;a++)f[d*A+a]=.5f*(lo[a]+hi[a]);
            }
            float o[B];block_layer<A*3,B>(f,quiet_conv,quiet_bias,o);
            float y=dot<B>(o,quiet_out)+quiet_last[0];
            if(!j||y>peak){peak=y;frame=j;}
            sum+=y;
        }
        float s=peak+quiet_mean[0]*(sum/12)+quiet_rule[0]*margin-quiet_rule[1];
        if(s>=0&&(ix<0||s>best)){
            ix=i;best=s;
            // The last 4096 samples overlap the previous frame. Match Snapshot::take.
            if(focus)*focus=i*TS_WINDOW+std::min(frame*4096,TS_WINDOW-4096)+2048;
        }
    }
    return ix;
}
}
