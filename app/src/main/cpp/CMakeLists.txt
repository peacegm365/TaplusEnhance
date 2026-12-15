cmake_minimum_required(VERSION 3.22)
project(taplus_ocr LANGUAGES C CXX ASM)

add_library(taplus_home SHARED home_native.cpp home_dart.S)
target_compile_features(taplus_home PRIVATE cxx_std_17)
target_link_libraries(taplus_home log dl)

# ncnn 的 Android 预编译包由构建脚本放在 app/vendor/<abi>，只作构建输入，不进 APK。
set(NCNN_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../vendor/${ANDROID_ABI})

add_library(ncnn SHARED IMPORTED)
set_target_properties(ncnn PROPERTIES
    IMPORTED_LOCATION ${NCNN_ROOT}/lib/libncnn.so
    IMPORTED_NO_SONAME TRUE
    INTERFACE_INCLUDE_DIRECTORIES ${NCNN_ROOT}/include/ncnn)

# ncnn 随模块一起分发，但它的预编译产物不带正确的 SONAME 目录，
# 所以由构建脚本拷进 jniLibs，避开 AGP 对 vendor 目录的忽略。
# Rank candidate lines before running the PP-OCRv5 recognizer.
add_library(taplus_ocr SHARED ppocr_jni.cpp force_ocr_select.c)

target_include_directories(taplus_ocr PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/ref)
target_link_libraries(taplus_ocr ncnn log jnigraphics dl android)