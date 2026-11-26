cmake_minimum_required(VERSION 3.22.1)
project(xq_assist_native CXX)

set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---------------------------------------------------------------------------
# 象眼（ElephantEye 3.31）内核
#
# 上游：https://github.com/xqbase/eleeye  commit 61c2f8b45c1acf8ec99326746ca0f8ab9bc8305f
# 许可：LGPL-2.1
#
# 用 -DCCHESS_A3800 走「嵌入式库」分支：该分支去掉全部 UCCI 文本协议与
# stdin/stdout 轮询，最佳着法通过全局 `Search.mvResult` 返回，正好适合 JNI 调用。
# 计时中断（GO_MODE_TIMER）在该分支下依然有效。
# ---------------------------------------------------------------------------
set(ELEEYE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/eleeye)

add_library(eleeye SHARED
        ${ELEEYE_DIR}/eleeye/pregen.cpp
        ${ELEEYE_DIR}/eleeye/position.cpp
        ${ELEEYE_DIR}/eleeye/genmoves.cpp
        ${ELEEYE_DIR}/eleeye/hash.cpp
        ${ELEEYE_DIR}/eleeye/movesort.cpp
        ${ELEEYE_DIR}/eleeye/preeval.cpp
        ${ELEEYE_DIR}/eleeye/evaluate.cpp
        ${ELEEYE_DIR}/eleeye/search.cpp)

target_include_directories(eleeye PUBLIC ${ELEEYE_DIR})

# CCHESS_A3800 必须同时作用于内核与 JNI 桥：search.h 的 SearchStruct 是否带
# mvResult 成员取决于该宏，两边的结构体布局必须一致。
target_compile_definitions(eleeye PUBLIC CCHESS_A3800)

target_compile_options(eleeye PRIVATE
        -DNDEBUG
        -O2
        -fno-exceptions
        -fno-rtti
        # 上游是 2004-2012 年的代码，部分写法在新 clang 下只是告警
        -w)

# JNI 桥
add_library(eleeye_jni SHARED eleeye_jni.cpp)

target_link_libraries(eleeye_jni PRIVATE eleeye)

target_compile_options(eleeye_jni PRIVATE
        -O2
        -fno-exceptions
        -fno-rtti
        -Wall)
