#include <jni.h>
#include <oboe/Oboe.h>
#include <memory>
#include <string>
#include <vector>

// Blocking-read microphone capture through Oboe/AAudio (low latency, exclusive,
// input preset Unprocessed -> VoicePerformance -> Generic).

static std::shared_ptr<oboe::AudioStream> gStream;
static std::vector<int16_t> gTmp;

static const char *presetName(oboe::InputPreset p) {
    switch (p) {
        case oboe::InputPreset::Generic: return "Generic";
        case oboe::InputPreset::Camcorder: return "Camcorder";
        case oboe::InputPreset::VoiceRecognition: return "VoiceRecognition";
        case oboe::InputPreset::VoiceCommunication: return "VoiceCommunication";
        case oboe::InputPreset::Unprocessed: return "Unprocessed";
        case oboe::InputPreset::VoicePerformance: return "VoicePerformance";
        default: return "Unknown";
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_innocent_layerkeyscapture_OboeRecorder_nOpen(JNIEnv *env, jobject) {
    const oboe::InputPreset presets[] = {
            oboe::InputPreset::Unprocessed,
            oboe::InputPreset::VoicePerformance,
            oboe::InputPreset::Generic};
    std::string lastErr = "no attempt";
    for (auto preset : presets) {
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Input)
                ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
                ->setSharingMode(oboe::SharingMode::Exclusive)
                ->setFormat(oboe::AudioFormat::I16)
                ->setChannelCount(oboe::ChannelCount::Mono)
                ->setInputPreset(preset);
        oboe::Result r = b.openStream(gStream);
        if (r == oboe::Result::OK && gStream) {
            std::string s = "OK;" + std::to_string(gStream->getSampleRate()) + ";" +
                            presetName(gStream->getInputPreset()) + " " +
                            (gStream->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio" : "OpenSLES") + " " +
                            (gStream->getSharingMode() == oboe::SharingMode::Exclusive ? "Exclusive" : "Shared") + " " +
                            (gStream->getPerformanceMode() == oboe::PerformanceMode::LowLatency ? "LowLatency" : "NoLowLatency") + " " +
                            std::to_string(gStream->getSampleRate()) + "Hz " +
                            std::to_string(gStream->getChannelCount()) + "ch";
            return env->NewStringUTF(s.c_str());
        }
        lastErr = oboe::convertToText(r);
        gStream.reset();
    }
    return env->NewStringUTF(("ERR;0;" + lastErr).c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_innocent_layerkeyscapture_OboeRecorder_nStart(JNIEnv *, jobject) {
    if (!gStream) return JNI_FALSE;
    return gStream->requestStart() == oboe::Result::OK ? JNI_TRUE : JNI_FALSE;
}

// Returns frames read (>= 0) or -1 on error.
extern "C" JNIEXPORT jint JNICALL
Java_com_innocent_layerkeyscapture_OboeRecorder_nRead(JNIEnv *env, jobject, jshortArray buf, jint frames) {
    if (!gStream) return -1;
    if ((int) gTmp.size() < frames) gTmp.resize(frames);
    auto res = gStream->read(gTmp.data(), frames, 100 * 1000 * 1000LL);
    if (!res) return -1;
    int n = res.value();
    if (n > 0) env->SetShortArrayRegion(buf, 0, n, gTmp.data());
    return n;
}

extern "C" JNIEXPORT void JNICALL
Java_com_innocent_layerkeyscapture_OboeRecorder_nClose(JNIEnv *, jobject) {
    if (gStream) {
        gStream->stop();
        gStream->close();
        gStream.reset();
    }
}
