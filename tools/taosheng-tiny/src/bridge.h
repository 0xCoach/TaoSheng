// TaoSheng Audio Tiny, offline lab ABI. Each simultaneous stream owns a separate instance.
// All capacities below count elements, not bytes. No API changes device or recording policy.
#pragma once
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
enum { TS_SAMPLE_RATE=16000, TS_WINDOW=48000, TS_MAX_BLOCK=288000, TS_ROW=63, TS_MAX_ROWS=6 };
enum ts_tag {
    TS_BABY_CRY=0, TS_DOG=1, TS_CAT=2, TS_WATER=3, TS_RAIL=4, TS_ROAD=5,
    TS_KEYBOARD_OR_PRINTER=6, TS_LAUGHTER=7, TS_APPLAUSE=8, TS_CROWD=9,
    TS_SPEECH=10, TS_SNORE=11, TS_COUGH=12, TS_TRAFFIC=13
};
typedef struct ts_report {
    uint32_t abi;
    uint32_t valid_samples;
    uint32_t rows;
    uint32_t media_samples;
    uint32_t child_cue;
    uint32_t reviewed;
    int32_t media;           // -1 unavailable, 0 not indicated, 1 background cue
    int32_t interruption;    // -1 unavailable, 0 uncertain absence, 1 possible foreground speech
    int32_t check_row;       // -1 unavailable, else zero-based 3 s window
    uint32_t labels[TS_MAX_ROWS]; // one bit per tag
} ts_report;
size_t ts_scene_bytes(void);
size_t ts_base_bytes(void);
void* ts_open(void);
const char* ts_expected_onnx_sha256(void);
void ts_trim(void* session);
void ts_destroy(void* session);
// 16-bit mono samples. The output is row-major float32 [1,1,128,frames]. Returns frames, or zero on error.
int ts_mel(void* session,const int16_t* samples,int n,float* mel,size_t capacity);
// Four consecutive outputs per row in this order: 36 scores, 4 adjusted, 16 projection, 7 ambience.
// One row per window, including a nonempty partial tail. DC-only windows should pass zero scores.
// 1 succeeds, 0 means no valid decision. Callers should preserve the original audio in either case.
int ts_decide(void* session,const int16_t* pcm,size_t count,
              const float* scores,size_t length,ts_report* report,size_t report_size_bytes);
// Optional local peak of the existing speech cue. No change to the ts_report ABI.
// focus_sample points to a separate int32_t, relative to pcm, or -1 if no cue.
// It estimates a frame center, not the start or end of an utterance.
int ts_decide_with_focus(void* session,const int16_t* pcm,size_t count,
                         const float* scores,size_t length,ts_report* report,size_t report_size_bytes,
                         int32_t* focus_sample);
// Optional outputs used by the advisory path only. Always preserve the caller's data.
// A supported background is not evidence of the absence of local speech.
// The weaker cue is never used to replace a positive interruption or clip audio.
typedef struct ts_review {
    int32_t focus_sample;
    int32_t supported_media;   // -1 not evaluated, 0 uncertain, 1 supporting evidence
    int32_t soft_sample;       // -1 unavailable, otherwise local position for internal protection
} ts_review;
int ts_inspect(void* session,const int16_t* pcm,size_t count,const float* scores,size_t length,
               ts_report* report,size_t report_bytes,ts_review* detail,size_t detail_bytes);
// Gap-only callers can get daily labels without allocating a context or calculating media.
// Same row layout. Media, interruption and check_row are always -1. No PCM required.
int ts_labels(size_t count,const float* scores,size_t length,ts_report* report,size_t report_bytes);
#ifdef __cplusplus
}
#endif
