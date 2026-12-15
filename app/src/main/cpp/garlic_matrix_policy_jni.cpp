/*
 * MATRIX private policy runtime over Garlic LLM.
 * Derived from Garlic LLM; GPL-3.0-or-later.
 * No chat, voice, network client or general-purpose tool execution is exposed.
 */

#include <jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>

#include "engine.h"
#include "tokenizer.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <new>
#include <string>
#include <vector>

#include <sys/stat.h>
#include <unistd.h>

#define MATRIX_AGENT_TAG "MATRIX-GARLIC"

namespace {

constexpr int MAX_PROMPT_TOKENS = 1024;
constexpr int MAX_OUTPUT_TOKENS = 160;
constexpr int MAX_MODEL_CONTEXT = 2048;

struct MatrixAgent {
    Engine engine{};
    Tokenizer tokenizer{};
    std::vector<uint8_t> tokenizerBytes;
    bool engineReady = false;
    bool tokenizerReady = false;
    std::mutex lock;
};

std::mutex g_error_mutex;
std::string g_last_error;

void clearLastError() {
    std::lock_guard<std::mutex> guard(g_error_mutex);
    g_last_error.clear();
}

void logError(const char* message) {
    const std::string detail = message ? message : "unknown error";
    {
        std::lock_guard<std::mutex> guard(g_error_mutex);
        g_last_error = detail;
    }
    __android_log_print(ANDROID_LOG_ERROR, MATRIX_AGENT_TAG, "%s", detail.c_str());
}

std::string jstringToString(JNIEnv* env, jstring value) {
    if (!value) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

bool ensureDirectory(const std::string& path) {
    if (path.empty()) return false;
    if (mkdir(path.c_str(), 0700) == 0 || errno == EEXIST) {
        struct stat info{};
        return stat(path.c_str(), &info) == 0 && S_ISDIR(info.st_mode);
    }
    return false;
}

bool copyAsset(AAssetManager* manager, const char* assetName, const std::string& destination,
               std::string* error) {
    AAsset* asset = AAssetManager_open(manager, assetName, AASSET_MODE_STREAMING);
    if (!asset) {
        if (error) *error = std::string("Missing packaged asset: ") + assetName;
        return false;
    }

    const std::string temporary = destination + ".part";
    FILE* output = fopen(temporary.c_str(), "wb");
    if (!output) {
        AAsset_close(asset);
        if (error) *error = std::string("Cannot create ") + temporary;
        return false;
    }

    std::array<uint8_t, 64 * 1024> buffer{};
    bool ok = true;
    for (;;) {
        const int count = AAsset_read(asset, buffer.data(), buffer.size());
        if (count < 0) {
            ok = false;
            break;
        }
        if (count == 0) break;
        if (fwrite(buffer.data(), 1, static_cast<size_t>(count), output) != static_cast<size_t>(count)) {
            ok = false;
            break;
        }
    }
    if (fflush(output) != 0) ok = false;
    if (fclose(output) != 0) ok = false;
    AAsset_close(asset);

    if (!ok || rename(temporary.c_str(), destination.c_str()) != 0) {
        unlink(temporary.c_str());
        if (error) *error = std::string("Could not install asset: ") + assetName;
        return false;
    }
    return true;
}

bool readFile(const std::string& path, std::vector<uint8_t>* bytes, std::string* error) {
    FILE* file = fopen(path.c_str(), "rb");
    if (!file) {
        if (error) *error = std::string("Cannot open ") + path;
        return false;
    }
    if (fseeko(file, 0, SEEK_END) != 0) {
        fclose(file);
        if (error) *error = "Cannot seek model support file.";
        return false;
    }
    const off_t size = ftello(file);
    if (size <= 0 || size > (256ll << 20) || fseeko(file, 0, SEEK_SET) != 0) {
        fclose(file);
        if (error) *error = "Model support file has an invalid size.";
        return false;
    }
    bytes->resize(static_cast<size_t>(size));
    const size_t readCount = fread(bytes->data(), 1, bytes->size(), file);
    fclose(file);
    if (readCount != bytes->size()) {
        bytes->clear();
        if (error) *error = "Model support file is truncated.";
        return false;
    }
    return true;
}

void freeTokenizer(Tokenizer* tokenizer) {
    if (!tokenizer) return;
    free(tokenizer->raw);
    free(tokenizer->raw_len);
    free(tokenizer->special);
    free(tokenizer->keys);
    free(tokenizer->rank);
    free(tokenizer->merged);
    memset(tokenizer, 0, sizeof(*tokenizer));
}

void engineProgress(void*, float fraction, const char* what) {
    __android_log_print(ANDROID_LOG_INFO, MATRIX_AGENT_TAG, "model %.0f%%: %s",
                        std::max(0.0f, std::min(100.0f, fraction * 100.0f)),
                        what ? what : "loading");
}

std::string decodeToken(const Tokenizer& tokenizer, uint32_t id) {
    const uint8_t* piece = nullptr;
    const int size = tok_piece(&tokenizer, id, &piece);
    if (size <= 0 || !piece) return {};
    return std::string(reinterpret_cast<const char*>(piece), static_cast<size_t>(size));
}

bool findSpecialToken(const Tokenizer& tokenizer, const char* spelling, uint32_t* tokenId) {
    if (!spelling || !tokenId) return false;
    const size_t length = std::strlen(spelling);
    if (length == 0 || length > UINT16_MAX) return false;
    for (uint32_t id = 0; id < tokenizer.n_vocab; ++id) {
        if (tokenizer.special[id] && tokenizer.raw_len[id] == length &&
            std::memcmp(tokenizer.raw[id], spelling, length) == 0) {
            *tokenId = id;
            return true;
        }
    }
    return false;
}

std::string evaluateLocked(MatrixAgent* agent, const std::string& observation, bool chatMode = false,
                           int outputTokenLimit = MAX_OUTPUT_TOKENS) {
    if (!agent || !agent->engineReady || !agent->tokenizerReady) {
        return "{\"error\":\"MATRIX_GARLIC_NOT_READY\"}";
    }

    // Only aggregate metrics and opaque IDs reach the model. Keys, peer secrets, raw config,
    // IP addresses, DNS contents and browsing data are intentionally excluded.
    static const char* policySystemText =
        "You are the internal network policy engine of MATRIX VPN. "
        "You are not a chat assistant. Analyse the JSON network observation and return exactly one "
        "JSON object with fields action, profile_id, confidence, reason_code. "
        "action must be CONNECT_PROFILE, KEEP_CURRENT, PROBE_PROFILE, or PROPOSE_FAILOVER. "
        "Use policy_scope and failover_required as the controlling task. "
        "For vpn_candidate_selection with tunnel_active false, choose CONNECT_PROFILE with exactly one candidate ID. "
        "For vpn_failover with failover_required true, choose PROPOSE_FAILOVER with exactly one alternative candidate ID. "
        "In vpn_failover scope do not choose KEEP_CURRENT. "
        "Use candidate_profile_ids as the complete authorization list; never invent an ID. "
        "Prefer recent successful HTTPS checks, fewer failures, lower measured HTTPS duration and higher measured throughput. "
        "Never request secrets or change emergency stop, firewall, DNS security, or tunnel protection. "
        "Output exactly one JSON object and no Markdown.\n";
    static const char* chatSystemText =
        "You are MATRIX AI, the Russian-speaking assistant built into the MATRIX VPN app. "
        "Speak naturally and helpfully in Russian. Answer the user's actual question, explain app status, "
        "and diagnose only from supplied information. Be honest about uncertainty. "
        "You have no network tools and cannot connect, disconnect, change profiles, inspect secrets, or run actions. "
        "Never claim you performed an action. Do not output JSON unless asked. Keep answers concise and practical.\n";

    std::vector<uint32_t> prompt;
    prompt.reserve(MAX_PROMPT_TOKENS);
    auto appendText = [&](const std::string& text) -> bool {
        if (prompt.size() >= MAX_PROMPT_TOKENS) return false;
        const int remaining = MAX_PROMPT_TOKENS - static_cast<int>(prompt.size());
        std::vector<uint32_t> encoded(static_cast<size_t>(remaining));
        const int count = tok_encode(&agent->tokenizer, text.c_str(), encoded.data(), remaining);
        if (count < 0 || count > remaining) return false;
        prompt.insert(prompt.end(), encoded.begin(), encoded.begin() + count);
        return true;
    };

    uint32_t thinkOpen = 0, thinkClose = 0;
    if (!findSpecialToken(agent->tokenizer, "<think>", &thinkOpen) ||
        !findSpecialToken(agent->tokenizer, "</think>", &thinkClose)) {
        return "{\"error\":\"MATRIX_THINK_TOKENS_MISSING\"}";
    }

    prompt.push_back(agent->engine.im_start);
    const char* systemText = chatMode ? chatSystemText : policySystemText;
    if (!appendText("system\n") || !appendText(systemText)) {
        return "{\"error\":\"MATRIX_PROMPT_TOO_LONG\"}";
    }
    prompt.push_back(agent->engine.im_end);
    if (!appendText("\n")) return "{\"error\":\"MATRIX_PROMPT_TOO_LONG\"}";

    prompt.push_back(agent->engine.im_start);
    if (!appendText("user\n") || !appendText(observation)) {
        return "{\"error\":\"MATRIX_PROMPT_TOO_LONG\"}";
    }
    prompt.push_back(agent->engine.im_end);
    if (!appendText("\n")) return "{\"error\":\"MATRIX_PROMPT_TOO_LONG\"}";

    // Match Qwen3.5's official no-thinking assistant prefix. Special tokens must be
    // inserted by ID; tok_encode deliberately handles plain text only.
    prompt.push_back(agent->engine.im_start);
    if (!appendText("assistant\n")) return "{\"error\":\"MATRIX_PROMPT_TOO_LONG\"}";
    prompt.push_back(thinkOpen);
    if (!appendText("\n\n")) return "{\"error\":\"MATRIX_PROMPT_TOO_LONG\"}";
    prompt.push_back(thinkClose);
    if (!appendText("\n\n") || prompt.empty() ||
        prompt.size() > static_cast<size_t>(agent->engine.max_seq > MAX_OUTPUT_TOKENS ?
                                            agent->engine.max_seq - MAX_OUTPUT_TOKENS : 0)) {
        return "{\"error\":\"MATRIX_PROMPT_TOO_LONG\"}";
    }

    engine_reset(&agent->engine);
    uint32_t next = 0;
    const uint32_t seed = 0x4D415452u;
    if (engine_run(&agent->engine, prompt.data(), static_cast<int>(prompt.size()), 0, 0.0f, seed, &next) != 0) {
        return "{\"error\":\"MATRIX_GARLIC_INFERENCE_FAILED\"}";
    }

    std::string response;
    response.reserve(512);
    int position = static_cast<int>(prompt.size());
    for (int generated = 0; generated < std::min(MAX_OUTPUT_TOKENS, std::max(1, outputTokenLimit)); ++generated) {
        if (next == agent->engine.im_end || next == agent->engine.eos || next == agent->engine.eos2) break;
        response += decodeToken(agent->tokenizer, next);
        uint32_t following = 0;
        if (engine_run(&agent->engine, &next, 1, position, 0.0f,
                       seed + static_cast<uint32_t>(generated + 1), &following) != 0) {
            return "{\"error\":\"MATRIX_GARLIC_INFERENCE_FAILED\"}";
        }
        next = following;
        ++position;
        if (position >= static_cast<int>(agent->engine.max_seq) - 1) break;
    }

    if (response.empty()) return "{\"error\":\"MATRIX_GARLIC_EMPTY_RESPONSE\"}";
    return response;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_org_matrixvpn_ai_GarlicMatrixPolicy_nativeCreate(JNIEnv* env, jobject,
                                                       jobject javaAssetManager,
                                                       jstring modelDirectory) {
    clearLastError();
    AAssetManager* assets = AAssetManager_fromJava(env, javaAssetManager);
    const std::string directory = jstringToString(env, modelDirectory);
    if (!assets || directory.empty() || !ensureDirectory(directory)) {
        logError("Invalid model directory or Android AssetManager.");
        return 0;
    }

    auto* agent = new (std::nothrow) MatrixAgent();
    if (!agent) {
        logError("Not enough memory to create MATRIX Garlic controller.");
        return 0;
    }

    std::string error;
    const std::string shaderPath = directory + "/qwen35.spv";
    const std::string tokenizerPath = directory + "/tokenizer.bin";
    const std::string modelIndexPath = directory + "/model.idx";
    const std::string weightsPath = directory + "/qwen3.5-0.8b-q4i.bin";
    if (access(shaderPath.c_str(), R_OK) != 0 &&
        !copyAsset(assets, "garlic/qwen35.spv", shaderPath, &error)) {
        logError(error.c_str());
        delete agent;
        return 0;
    }
    if (access(tokenizerPath.c_str(), R_OK) != 0 &&
        !copyAsset(assets, "garlic/tokenizer.bin", tokenizerPath, &error)) {
        logError(error.c_str());
        delete agent;
        return 0;
    }

    // The official model weights, PMQ5 index and tokenizer are packaged inside
    // the APK. Copy them to app-private storage on first launch; no external ZIP
    // download or user-selected model file is required.
    if (access(modelIndexPath.c_str(), R_OK) != 0 &&
        !copyAsset(assets, "garlic/model.idx", modelIndexPath, &error)) {
        logError(error.c_str());
        delete agent;
        return 0;
    }
    if (access(weightsPath.c_str(), R_OK) != 0 &&
        !copyAsset(assets, "garlic/qwen3.5-0.8b-q4i.bin", weightsPath, &error)) {
        logError(error.c_str());
        delete agent;
        return 0;
    }

    if (!readFile(tokenizerPath, &agent->tokenizerBytes, &error)) {
        logError(error.c_str());
        delete agent;
        return 0;
    }
    const int tokenizerStatus = tok_load(&agent->tokenizer,
                                         agent->tokenizerBytes.data(),
                                         agent->tokenizerBytes.size());
    if (tokenizerStatus != 0) {
        logError("Garlic tokenizer.bin is invalid or was truncated.");
        freeTokenizer(&agent->tokenizer);
        delete agent;
        return 0;
    }
    agent->tokenizerReady = true;

    const std::string modelIndex = directory + "/model.idx";
    if (access(modelIndex.c_str(), R_OK) != 0 || access(weightsPath.c_str(), R_OK) != 0) {
        logError("The installed model pack is missing model.idx.");
        freeTokenizer(&agent->tokenizer);
        delete agent;
        return 0;
    }

    if (engine_init(&agent->engine, directory.c_str(), engineProgress, nullptr) != 0) {
        logError(agent->engine.error);
        engine_close(&agent->engine);
        freeTokenizer(&agent->tokenizer);
        delete agent;
        return 0;
    }

    // Qwen's output projection may have zero-padded rows. Those rows are not valid
    // tokenizer IDs; clamp both sampling and all subsequent token decoding to PTOK.
    if (agent->tokenizer.n_vocab == 0 ||
        agent->tokenizer.n_vocab > agent->engine.vocab ||
        agent->engine.vocab - agent->tokenizer.n_vocab > 1024u ||
        agent->engine.im_start >= agent->tokenizer.n_vocab ||
        agent->engine.im_end >= agent->tokenizer.n_vocab ||
        agent->engine.eos >= agent->tokenizer.n_vocab ||
        agent->engine.eos2 >= agent->tokenizer.n_vocab) {
        logError("Qwen projection vocabulary and Garlic tokenizer IDs are inconsistent.");
        engine_close(&agent->engine);
        freeTokenizer(&agent->tokenizer);
        delete agent;
        return 0;
    }
    agent->engine.sampling_vocab = agent->tokenizer.n_vocab;

    // Do not advertise MATRIX AI as ready until the real Garlic Qwen path has
    // completed a GPU token pass and returned a valid tokenizer ID.
    const uint32_t bootToken = agent->engine.im_start;
    uint32_t bootOutput = 0;
    if (engine_run(&agent->engine, &bootToken, 1, 0, 0.0f, 0x4D415452u, &bootOutput) != 0 ||
        bootOutput >= agent->engine.sampling_vocab) {
        logError(agent->engine.error[0] ? agent->engine.error :
                 "Garlic Qwen GPU smoke test returned an invalid token ID.");
        engine_close(&agent->engine);
        freeTokenizer(&agent->tokenizer);
        delete agent;
        return 0;
    }
    engine_reset(&agent->engine);
    agent->engineReady = true;

    // Verify the exact chat prompt/tokenization/GPU decode path before reporting Garlic ONLINE.
    // The previous startup check only decoded one raw token and did not exercise chatMode.
    const std::string chatProbe = evaluateLocked(
        agent, "Ответь коротко по-русски: привет.", true, 8
    );
    if (chatProbe.empty() || chatProbe.rfind("{\\"error\\":", 0) == 0) {
        logError((std::string("Garlic chat self-test failed: ") + chatProbe).c_str());
        agent->engineReady = false;
        engine_close(&agent->engine);
        freeTokenizer(&agent->tokenizer);
        delete agent;
        return 0;
    }
    engine_reset(&agent->engine);
    __android_log_print(ANDROID_LOG_INFO, MATRIX_AGENT_TAG,
                        "Garlic chat self-test passed; sample: %.80s", chatProbe.c_str());

    __android_log_print(ANDROID_LOG_INFO, MATRIX_AGENT_TAG,
                        "Garlic Qwen3.5 engine initialized: %u layers, %u context, %u vocabulary.",
                        agent->engine.n_layers, agent->engine.max_seq, agent->engine.vocab);
    return reinterpret_cast<jlong>(agent);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_matrixvpn_ai_GarlicMatrixPolicy_nativeGetLastError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> guard(g_error_mutex);
    return env->NewStringUTF(g_last_error.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_matrixvpn_ai_GarlicMatrixPolicy_nativeEvaluate(JNIEnv* env, jobject, jlong handle,
                                                         jstring observationJson) {
    auto* agent = reinterpret_cast<MatrixAgent*>(handle);
    if (!agent || !observationJson) {
        return env->NewStringUTF("{\"error\":\"MATRIX_GARLIC_NOT_READY\"}");
    }
    const std::string observation = jstringToString(env, observationJson);
    if (observation.empty() || observation.size() > 64 * 1024) {
        return env->NewStringUTF("{\"error\":\"MATRIX_INVALID_OBSERVATION\"}");
    }
    std::lock_guard<std::mutex> guard(agent->lock);
    const std::string result = evaluateLocked(agent, observation);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_matrixvpn_ai_GarlicMatrixPolicy_nativeChat(JNIEnv* env, jobject, jlong handle,
                                                     jstring userMessage) {
    auto* agent = reinterpret_cast<MatrixAgent*>(handle);
    if (!agent || !userMessage) {
        return env->NewStringUTF("MATRIX AI сейчас не готов. Нажмите «Пробудить» и дождитесь статуса GARLIC ONLINE.");
    }
    const std::string message = jstringToString(env, userMessage);
    if (message.empty() || message.size() > 6000) {
        return env->NewStringUTF("Сообщение пустое или слишком длинное. Сократите его и отправьте ещё раз.");
    }
    std::lock_guard<std::mutex> guard(agent->lock);
    const std::string result = evaluateLocked(agent, message, true);
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_org_matrixvpn_ai_GarlicMatrixPolicy_nativeClose(JNIEnv*, jobject, jlong handle) {
    auto* agent = reinterpret_cast<MatrixAgent*>(handle);
    if (!agent) return;
    {
        std::lock_guard<std::mutex> guard(agent->lock);
        if (agent->engineReady) engine_close(&agent->engine);
        agent->engineReady = false;
        if (agent->tokenizerReady) freeTokenizer(&agent->tokenizer);
        agent->tokenizerReady = false;
    }
    delete agent;
}
