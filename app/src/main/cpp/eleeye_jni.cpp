// 象眼（ElephantEye 3.31）JNI 桥。
//
// 用 -DCCHESS_A3800 编译的嵌入式分支：没有 UCCI 文本协议、没有 stdin/stdout，
// 最佳着法由 `Search.mvResult` 返回。全局状态（Preroll/Search/置换表）不可重入，
// 调用方必须串行调用（Kotlin 侧 EleeyeEngine 用单线程 dispatcher 保证）。
//
// 坐标换算：象眼格子 sq = x + (y << 4)，x = sq & 15、y = sq >> 4，
// 其中 x 从 FILE_LEFT=3 开始、y 从 RANK_TOP=3 开始，且 y 方向与内部棋盘一致
// （y 小 = 黑方底线），因此只需要减去偏移，无需上下翻转。
// 着法编码：mv = src | (dst << 8)。

#include <jni.h>
#include <string.h>
#include <stdio.h>

#include "eleeye/position.h"
#include "eleeye/hash.h"
#include "eleeye/search.h"
#include "eleeye/pregen.h"

namespace {

const int kFileLeft = 3;
const int kRankTop = 3;

// ucci.h 里定义 UCCI_MAX_DEPTH = 32，但 CCHESS_A3800 分支不包含 ucci.h。
// eleeye.cpp 的 GO_MODE_TIMER 分支同样传 32，这里保持一致。
const int kMaxDepth = 32;

bool gInitialized = false;

inline int squareOf(int x, int y) {
    return COORD_XY(x + kFileLeft, y + kRankTop);
}

inline int xOfSquare(int sq) {
    return FILE_X(sq) - kFileLeft;
}

inline int yOfSquare(int sq) {
    return RANK_Y(sq) - kRankTop;
}

// PreGenInit() 里有大量 const 查表数组，且会初始化 Zobrist，只能做一次。
void ensureInit() {
    if (gInitialized) return;
    PreGenInit();
    NewHash(22); // 4MB 置换表：手机内存友好，搜索深度足够
    Search.rc4Random.InitRand();
    Search.nCountMask = 4095;
    Search.nBanMoves = 0;
    Search.bBatch = true;  // 批处理模式：搜索中断例程不读 stdin
    Search.bDebug = false;
    gInitialized = true;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_xq_assist_engine_eleeye_EleeyeNative_nativeInit(
        JNIEnv *env, jclass clazz, jint hashScale) {
    (void) env;
    (void) clazz;
    ensureInit();
    if (hashScale >= 16 && hashScale <= 26) {
        DelHash();
        NewHash(hashScale);
    }
    return JNI_TRUE;
}

// 返回 0 表示没有着法；否则为 mv = src | (dst << 8)
JNIEXPORT jint JNICALL
Java_com_xq_assist_engine_eleeye_EleeyeNative_nativeSearch(
        JNIEnv *env, jclass clazz,
        jstring fen, jint thinkMs, jboolean knowledge, jint randomMask) {
    (void) clazz;
    ensureInit();
    if (fen == nullptr) return 0;

    const char *cFen = env->GetStringUTFChars(fen, nullptr);
    if (cFen == nullptr) return 0;

    Search.pos.FromFen(cFen);
    env->ReleaseStringUTFChars(fen, cFen);

    Search.pos.nDistance = 0;
    Search.pos.PreEvaluate();

    Search.bQuit = false;
    Search.bPonder = false;
    Search.bDraw = false;
    Search.bUseBook = false;   // 开局库需要真实路径；LocatePath 在 .so 里不可靠
    Search.bUseHash = true;
    Search.bNullMove = true;
    Search.bKnowledge = knowledge == JNI_TRUE;
    Search.bIdle = false;
    Search.nRandomMask = randomMask;
    Search.nBanMoves = 0;
    Search.mvResult = 0;

    int ms = thinkMs;
    if (ms < 20) ms = 20;
    if (ms > 20000) ms = 20000;
    Search.nGoMode = GO_MODE_TIMER;
    Search.nProperTimer = ms;
    Search.nMaxTimer = ms;

    SearchMain(kMaxDepth);

    return Search.mvResult;
}

JNIEXPORT void JNICALL
Java_com_xq_assist_engine_eleeye_EleeyeNative_nativeRelease(
        JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    if (!gInitialized) return;
    DelHash();
    gInitialized = false;
}

// 供测试与调试：把象眼的走法编码转成可读串，如 "b2e2"
JNIEXPORT jstring JNICALL
Java_com_xq_assist_engine_eleeye_EleeyeNative_nativeMoveToString(
        JNIEnv *env, jclass clazz, jint mv) {
    (void) clazz;
    uint32_t coord = MOVE_COORD(mv);
    char buf[5];
    memcpy(buf, &coord, 4);
    buf[4] = '\0';
    return env->NewStringUTF(buf);
}

// 供测试：棋盘坐标 -> 象眼坐标（便于校验换算是否一致）
JNIEXPORT jint JNICALL
Java_com_xq_assist_engine_eleeye_EleeyeNative_nativeSquareOf(
        JNIEnv *env, jclass clazz, jint x, jint y) {
    (void) env;
    (void) clazz;
    return squareOf(x, y);
}

JNIEXPORT jint JNICALL
Java_com_xq_assist_engine_eleeye_EleeyeNative_nativeXOfSquare(
        JNIEnv *env, jclass clazz, jint sq) {
    (void) env;
    (void) clazz;
    return xOfSquare(sq);
}

JNIEXPORT jint JNICALL
Java_com_xq_assist_engine_eleeye_EleeyeNative_nativeYOfSquare(
        JNIEnv *env, jclass clazz, jint sq) {
    (void) env;
    (void) clazz;
    return yOfSquare(sq);
}

} // extern "C"
