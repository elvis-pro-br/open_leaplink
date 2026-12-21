// Decodificador ALAC (Apple Lossless) do CarPlay por cabo, sobre o decoder de
// referência da Apple (alac/, Apache-2.0). A central não tem `audio/alac` no
// MediaCodec (media_codecs*.xml do C10), então ele vem embutido.
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <new>
#include <vector>

#include "ALACBitUtilities.h"
#include "ALACDecoder.h"

namespace {
struct Alac {
    ALACDecoder decoder;
    uint32_t frameLength = 0;
    uint32_t channels = 0;
    std::vector<uint8_t> input;
    std::vector<int16_t> output;
};

// ALACSpecificConfig (ALACMagicCookieDescription.txt), 24 bytes big-endian.
void putBe32(uint8_t* p, uint32_t v) {
    p[0] = v >> 24; p[1] = v >> 16; p[2] = v >> 8; p[3] = v;
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_leaplink_app_transport_usb_carplay_AlacDecoderNative_nativeCreate(
        JNIEnv*, jclass, jint frameLength, jint sampleRate, jint channels, jint bitDepth) {
    if (frameLength <= 0 || frameLength > 16384 || sampleRate <= 0 ||
        channels < 1 || channels > 2 || bitDepth != 16) return 0;
    uint8_t cookie[24] = {};
    putBe32(cookie, static_cast<uint32_t>(frameLength));
    cookie[4] = 0;                              // compatibleVersion
    cookie[5] = static_cast<uint8_t>(bitDepth);
    cookie[6] = 40;                             // pb
    cookie[7] = 10;                             // mb
    cookie[8] = 14;                             // kb
    cookie[9] = static_cast<uint8_t>(channels);
    cookie[10] = 0; cookie[11] = 255;           // maxRun
    putBe32(cookie + 12, 0);                    // maxFrameBytes
    putBe32(cookie + 16, 0);                    // avgBitRate
    putBe32(cookie + 20, static_cast<uint32_t>(sampleRate));
    auto* alac = new (std::nothrow) Alac();
    if (alac == nullptr) return 0;
    if (alac->decoder.Init(cookie, sizeof(cookie)) != ALAC_noErr) {
        delete alac;
        return 0;
    }
    alac->frameLength = static_cast<uint32_t>(frameLength);
    alac->channels = static_cast<uint32_t>(channels);
    alac->output.resize(static_cast<size_t>(frameLength) * channels);
    return reinterpret_cast<jlong>(alac);
}

/** Um pacote ALAC → PCM 16 bits little-endian intercalado; null se o pacote é inválido. */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_leaplink_app_transport_usb_carplay_AlacDecoderNative_nativeDecode(
        JNIEnv* env, jclass, jlong handle, jbyteArray packet) {
    auto* alac = reinterpret_cast<Alac*>(handle);
    if (alac == nullptr || packet == nullptr) return nullptr;
    const jsize size = env->GetArrayLength(packet);
    if (size <= 0) return nullptr;
    // Folga zerada no fim: o leitor de bits espia alguns bytes além do pacote.
    alac->input.assign(static_cast<size_t>(size) + 16, 0);
    env->GetByteArrayRegion(packet, 0, size, reinterpret_cast<jbyte*>(alac->input.data()));
    BitBuffer bits;
    BitBufferInit(&bits, alac->input.data(), static_cast<uint32_t>(size));
    uint32_t samples = 0;
    const int32_t status = alac->decoder.Decode(&bits, reinterpret_cast<uint8_t*>(alac->output.data()),
        alac->frameLength, alac->channels, &samples);
    if (status != ALAC_noErr || samples > alac->frameLength) return nullptr;
    const jsize bytes = static_cast<jsize>(samples * alac->channels * sizeof(int16_t));
    jbyteArray out = env->NewByteArray(bytes);
    if (out != nullptr && bytes > 0) {
        // O decoder escreve na ordem nativa; o ARM64 da central é little-endian.
        env->SetByteArrayRegion(out, 0, bytes, reinterpret_cast<const jbyte*>(alac->output.data()));
    }
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_leaplink_app_transport_usb_carplay_AlacDecoderNative_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<Alac*>(handle);
}
