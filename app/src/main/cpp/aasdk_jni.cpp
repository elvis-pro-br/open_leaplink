/*
 * aasdk_jni.cpp — JNI entry point for aasdk-in-app.
 *
 * Exposes native methods to Kotlin's AasdkNative class.
 * Manages the JniSession lifecycle and dispatches calls.
 */
#include <jni.h>
#include <android/log.h>

#include <memory>
#include <pthread.h>
#include <string>
#include <mutex>
#include <atomic>
#include <cerrno>
#include <cstring>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>

#include "jni_session.h"
#include "jni_log_bridge.h"
#include "native_crash_handler.h"

#define LOG_TAG "OAL-AasdkJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static JavaVM* gJvm = nullptr;
static std::mutex gSessionMutex;  // protects create/start/stop (rare)
static std::shared_ptr<leaplink::jni::JniSession> gSession;
static std::atomic<jlong> gSessionGeneration{0};

// Lock-free snapshot for hot-path calls (touch, sensor, mic, keyframe).
// Writers (create/stop) update under gSessionMutex then store atomically.
static std::shared_ptr<leaplink::jni::JniSession> getSession() {
    return std::atomic_load(&gSession);
}

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/)
{
    gJvm = vm;
    JNIEnv* env = nullptr;
    vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (env) {
        leaplink::jni::oal_jni_log_init(env, vm);
    }
    LOGI("leaplink-jni loaded");
    return JNI_VERSION_1_6;
}

// Diagnóstico do veículo (câmeras do LMOS), autorizado pelo dono do carro em 21/10/2026:
// as classes do sistema de câmeras da central estão na lista de APIs ocultas, e o Android
// nega a reflexão a um app com targetSdk atual (teste81: "blacklist, reflection, denied").
// Uma thread nativa anexada sem nenhum quadro Java não tem "chamador" para o Android
// conferir; dali o VMRuntime aceita isentar as APIs do processo. Só o botão de teste da
// câmera, no Diagnóstico, chama isto; o uso normal do app nunca passa por aqui.
namespace {
struct HiddenApiExemption {
    JavaVM* vm = nullptr;
    std::string error;
};

std::string pendingJavaError(JNIEnv* env, const char* stage) {
    if (!env->ExceptionCheck()) return {};
    env->ExceptionClear();
    return std::string(stage) + ": exceção Java";
}

void* exemptHiddenApis(void* raw) {
    auto* job = static_cast<HiddenApiExemption*>(raw);
    JNIEnv* env = nullptr;
    if (job->vm->AttachCurrentThread(&env, nullptr) != JNI_OK || env == nullptr) {
        job->error = "AttachCurrentThread falhou";
        return nullptr;
    }
    do {
        jclass runtimeClass = env->FindClass("dalvik/system/VMRuntime");
        if (!(job->error = pendingJavaError(env, "VMRuntime")).empty() || !runtimeClass) break;
        jmethodID getRuntime = env->GetStaticMethodID(runtimeClass, "getRuntime", "()Ldalvik/system/VMRuntime;");
        if (!(job->error = pendingJavaError(env, "getRuntime")).empty() || !getRuntime) break;
        jmethodID setExemptions = env->GetMethodID(runtimeClass, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
        if (!(job->error = pendingJavaError(env, "setHiddenApiExemptions")).empty() || !setExemptions) break;
        jobject runtime = env->CallStaticObjectMethod(runtimeClass, getRuntime);
        if (!(job->error = pendingJavaError(env, "getRuntime()")).empty() || !runtime) break;
        jclass stringClass = env->FindClass("java/lang/String");
        jobjectArray prefixes = env->NewObjectArray(1, stringClass, env->NewStringUTF("L"));
        env->CallVoidMethod(runtime, setExemptions, prefixes);
        job->error = pendingJavaError(env, "setHiddenApiExemptions()");
    } while (false);
    job->vm->DetachCurrentThread();
    return nullptr;
}
}  // namespace

extern "C" {

/*
 * Class:     com_leaplink_app_diagnostics_vehicle_HiddenApiAccess
 * Method:    nativeExemptAll — "" quando deu certo, senão o motivo.
 */
JNIEXPORT jstring JNICALL
Java_com_leaplink_app_diagnostics_vehicle_HiddenApiAccess_nativeExemptAll(JNIEnv* env, jclass /*clazz*/)
{
    HiddenApiExemption job;
    env->GetJavaVM(&job.vm);
    pthread_t thread;
    if (pthread_create(&thread, nullptr, exemptHiddenApis, &job) != 0) {
        return env->NewStringUTF("pthread_create falhou");
    }
    pthread_join(thread, nullptr);
    LOGI("hidden API exemption: %s", job.error.empty() ? "ok" : job.error.c_str());
    return env->NewStringUTF(job.error.c_str());
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeInstallCrashHandler
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeInstallCrashHandler(
    JNIEnv* env, jclass /*clazz*/, jstring crashDir)
{
    const char* dir = env->GetStringUTFChars(crashDir, nullptr);
    oal_install_native_crash_handler(dir);
    env->ReleaseStringUTFChars(crashDir, dir);
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeCreateSession
 */
JNIEXPORT jlong JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeCreateSession(
    JNIEnv* /*env*/, jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        LOGW("Session already exists, destroying old one");
        gSession->stop();
        std::atomic_store(&gSession, std::shared_ptr<leaplink::jni::JniSession>());
    }
    auto session = std::make_shared<leaplink::jni::JniSession>(gJvm);
    std::atomic_store(&gSession, session);
    const jlong generation = gSessionGeneration.fetch_add(1) + 1;
    LOGI("Native session created generation=%lld", static_cast<long long>(generation));
    return generation;
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeStartSession
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeStartSession(
    JNIEnv* env, jclass /*clazz*/,
    jobject transportPipe, jobject callback, jobject sdrConfig)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    auto session = std::atomic_load(&gSession);
    if (!session) {
        LOGE("No session — call createSession first");
        return;
    }
    session->start(env, transportPipe, callback, sdrConfig);
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeStopSession
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeStopSession(
    JNIEnv* /*env*/, jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    auto session = std::atomic_load(&gSession);
    if (session) {
        session->stop();
        std::atomic_store(&gSession, std::shared_ptr<leaplink::jni::JniSession>());
    }
    LOGI("Native session stopped and destroyed");
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeShutdownGracefully
 *
 * Sends a ByeBye to the phone, then tears the session down. Use when the
 * disconnect is EXPECTED (ignition off, user exit) so the phone is told rather
 * than left to discover the drop via its ~9s ping timeout. Bounded by
 * timeoutMs — the head unit may be seconds from losing power.
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeShutdownGracefully(
    JNIEnv* env, jclass /*clazz*/, jstring reason, jint timeoutMs)
{
    std::string reasonStr = "shutdown";
    if (reason) {
        const char* c = env->GetStringUTFChars(reason, nullptr);
        if (c) { reasonStr = c; env->ReleaseStringUTFChars(reason, c); }
    }
    // Deliberately NOT holding gSessionMutex across the call: shutdownGracefully
    // returns immediately (the teardown happens on a detached worker once the
    // ByeBye resolves), and nativeStopSession may run concurrently.
    auto session = std::atomic_load(&gSession);
    if (session) {
        session->shutdownGracefully(reasonStr, timeoutMs);
    } else {
        LOGI("nativeShutdownGracefully: no active session");
    }
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSendTouchEvent
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSendTouchEvent(
    JNIEnv* /*env*/, jclass /*clazz*/,
    jint action, jint pointerId, jfloat x, jfloat y, jint pointerCount)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->sendTouchEvent(action, pointerId, x, y, pointerCount);
    }
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSendMultiTouchEvent
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSendMultiTouchEvent(
    JNIEnv* env, jclass /*clazz*/,
    jint action, jint actionIndex, jintArray ids, jfloatArray xs, jfloatArray ys)
{
    auto session = getSession();
    if (!session) return;

    jsize count = env->GetArrayLength(ids);
    jint* idArr = env->GetIntArrayElements(ids, nullptr);
    jfloat* xArr = env->GetFloatArrayElements(xs, nullptr);
    jfloat* yArr = env->GetFloatArrayElements(ys, nullptr);

    session->sendMultiTouchEvent(action, actionIndex, idArr, xArr, yArr, count);

    env->ReleaseIntArrayElements(ids, idArr, JNI_ABORT);
    env->ReleaseFloatArrayElements(xs, xArr, JNI_ABORT);
    env->ReleaseFloatArrayElements(ys, yArr, JNI_ABORT);
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSendKeyEvent
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSendKeyEvent(
    JNIEnv* /*env*/, jclass /*clazz*/,
    jint keyCode, jboolean isDown)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->sendKeyEvent(keyCode, isDown);
    }
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSendKeyPress
 */
JNIEXPORT jboolean JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSendKeyPress(
    JNIEnv* /*env*/, jclass /*clazz*/, jint keyCode, jlong expectedGeneration)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    auto session = std::atomic_load(&gSession);
    if (!session || gSessionGeneration.load() != expectedGeneration) return JNI_FALSE;
    return session->sendKeyPress(keyCode) ? JNI_TRUE : JNI_FALSE;
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSendVehicleSensor
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSendVehicleSensor(
    JNIEnv* env, jclass /*clazz*/,
    jint sensorType, jbyteArray data)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (!gSession) return;

    jsize len = env->GetArrayLength(data);
    auto* bytes = env->GetByteArrayElements(data, nullptr);
    gSession->sendVehicleSensor(sensorType,
        reinterpret_cast<const uint8_t*>(bytes), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSendMicAudio
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSendMicAudio(
    JNIEnv* env, jclass /*clazz*/,
    jbyteArray data)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (!gSession) return;

    jsize len = env->GetArrayLength(data);
    auto* bytes = env->GetByteArrayElements(data, nullptr);
    gSession->sendMicAudio(
        reinterpret_cast<const uint8_t*>(bytes), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSetProjectionFocus
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSetProjectionFocus(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean projected)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->setProjectionFocus(projected == JNI_TRUE);
    }
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativePulseVideoFocusForKeyframe
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativePulseVideoFocusForKeyframe(
    JNIEnv* /*env*/, jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->pulseVideoFocusForKeyframe();
    }
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeUpdateUiConfig
 */
JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeUpdateUiConfig(
    JNIEnv* /*env*/, jclass /*clazz*/, jint top, jint bottom, jint left, jint right)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->updateUiConfig(top, bottom, left, right);
    }
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeUsbResetDevice
 *
 * Reset de porta USB pelo fd de um UsbDeviceConnection aberto. Para o
 * celular equivale a desplugar e replugar: ele sai do modo acessorio e o
 * Android Auto abandona a sessao anterior. Retorna 0 ou -errno.
 */
JNIEXPORT jint JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeUsbResetDevice(
    JNIEnv* /*env*/, jclass /*clazz*/, jint fd)
{
    if (fd < 0) return -EBADF;
    if (ioctl(fd, USBDEVFS_RESET, 0) < 0) {
        int err = errno;
        __android_log_print(ANDROID_LOG_WARN, "LeapLink-JNI",
                            "USBDEVFS_RESET failed: %s", strerror(err));
        return -err;
    }
    return 0;
}

JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeRequestClusterKeyframe(
    JNIEnv* /*env*/, jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->requestClusterKeyframe();
    }
}

JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeRequestKeyframe(
    JNIEnv* /*env*/, jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) {
        gSession->requestKeyframe();
    }
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeSetHeadUnitMuted
 */
JNIEXPORT jboolean JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSetHeadUnitMuted(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean muted, jlong expectedGeneration)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    auto session = std::atomic_load(&gSession);
    if (!session || gSessionGeneration.load() != expectedGeneration) return JNI_FALSE;
    return session->setHeadUnitMuted(muted == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativePrimeHeadUnitMuted(
    JNIEnv* /*env*/, jclass /*clazz*/, jboolean muted, jlong expectedGeneration)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    auto session = std::atomic_load(&gSession);
    if (!session || gSessionGeneration.load() != expectedGeneration) return JNI_FALSE;
    return session->primeHeadUnitMuted(muted == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

// Typed vehicle sensor JNI methods — each calls the corresponding C++ method
// that builds the correct SensorBatch protobuf and sends via sensorChannel_.

#define SENSOR_JNI(Name, ...) \
JNIEXPORT void JNICALL \
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeSend##Name( \
    JNIEnv* /*env*/, jclass /*clazz*/, __VA_ARGS__)

SENSOR_JNI(Speed, jint speedMmPerS) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendSpeedSensor(speedMmPerS);
}

SENSOR_JNI(Gear, jint gear) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendGearSensor(gear);
}

SENSOR_JNI(ParkingBrake, jboolean engaged) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendParkingBrakeSensor(engaged);
}

SENSOR_JNI(NightMode, jboolean night) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendNightModeSensor(night);
}

SENSOR_JNI(DrivingStatus, jboolean moving) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendDrivingStatusSensor(moving);
}

SENSOR_JNI(Fuel, jint levelPct, jint rangeM, jboolean lowFuel) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendFuelSensor(levelPct, rangeM, lowFuel);
}

SENSOR_JNI(EnergyModel, jint batteryLevelWh, jint batteryCapacityWh, jint rangeM, jint chargeRateW,
                       jfloat drivingWhPerKm, jfloat auxWhPerKm, jfloat aeroCoef,
                       jfloat reservePct, jint maxChargeW, jint maxDischargeW) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendEnergyModelSensor(
        batteryLevelWh, batteryCapacityWh, rangeM, chargeRateW,
        drivingWhPerKm, auxWhPerKm, aeroCoef, reservePct, maxChargeW, maxDischargeW);
}

SENSOR_JNI(Accelerometer, jint xE3, jint yE3, jint zE3) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendAccelerometerSensor(xE3, yE3, zE3);
}

SENSOR_JNI(Gyroscope, jint rxE3, jint ryE3, jint rzE3) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendGyroscopeSensor(rxE3, ryE3, rzE3);
}

SENSOR_JNI(Compass, jint bearingE6, jint pitchE6, jint rollE6) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendCompassSensor(bearingE6, pitchE6, rollE6);
}

SENSOR_JNI(Rpm, jint rpmE3) {
    std::lock_guard<std::mutex> lock(gSessionMutex);
    if (gSession) gSession->sendRpmSensor(rpmE3);
}

/*
 * Class:     com_leaplink_app_transport_aasdk_AasdkNative
 * Method:    nativeIsStreaming
 */
JNIEXPORT jboolean JNICALL
Java_com_leaplink_app_transport_aasdk_AasdkNative_nativeIsStreaming(
    JNIEnv* /*env*/, jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gSessionMutex);
    return gSession ? gSession->isStreaming() : JNI_FALSE;
}

} // extern "C"
