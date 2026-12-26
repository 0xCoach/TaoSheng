cmake_minimum_required(VERSION 3.5.0)
project(taoaac)

set(NATIVERENDER_ROOT_PATH ${CMAKE_CURRENT_SOURCE_DIR})

include_directories(${NATIVERENDER_ROOT_PATH})
include_directories(${HMOS_SDK_NATIVE}/sysroot/usr/include)

find_library(cann_lib hiai_foundation)

add_library(taoaac SHARED aac_export.cpp sv_mslite.cpp sv_cann.cpp audio_tagging_fix.cpp speaker_embed_fix.cpp diarize_fix.cpp vad_fix.cpp)

add_library(sherpa_c_api SHARED IMPORTED)
set_target_properties(sherpa_c_api PROPERTIES
    IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/../../../oh_modules/sherpa_onnx/libs/arm64-v8a/libsherpa-onnx-c-api.so)

add_library(onnxruntime SHARED IMPORTED)
set_target_properties(onnxruntime PROPERTIES
    IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/../../../oh_modules/sherpa_onnx/libs/arm64-v8a/libonnxruntime.so)

target_link_libraries(taoaac PUBLIC
    libace_napi.z.so
    libhilog_ndk.z.so
    libmindspore_lite_ndk.so
    ${cann_lib}
    libneural_network_core.so
    libnative_media_codecbase.so
    libnative_media_core.so
    libnative_media_acodec.so
    libnative_media_avmuxer.so
    sherpa_c_api
    onnxruntime
)


