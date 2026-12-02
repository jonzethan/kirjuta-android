#include <jni.h>
#include <android/log.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <math.h>
#include "whisper.h"

#define TAG "KirjutaNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// Lubab ainult ühe kodeerija käivituse. Muidu teeb whisper.cpp tüki lõpuosa (mida mudel ei
// kirjutanud) jaoks uue täis 30 s akna (~2x aeg); TÄPSUSTA liidab selle osa hoopis järgmise aknaga.
static bool only_first_encode(struct whisper_context *ctx, struct whisper_state *state, void *user_data) {
    int *n = (int *) user_data;
    return (*n)++ == 0;
}

// Kordamise piir (sama mis Macis): kui tokeneid on eelarvest rohkem, luba ainult teksti lõpp (EOT).
// Jooksva teksti katkestamine (dikteerimine): lõplik lause ei pea ootama.
static volatile int g_abort = 0;
static bool abort_cb(void *user_data) { return g_abort != 0; }

JNIEXPORT void JNICALL
Java_ee_kirjuta_offline_engine_WhisperNative_nativeSetAbort(JNIEnv *env, jclass clazz, jboolean on) {
    g_abort = on ? 1 : 0;
}

struct token_budget { int budget; };
static void budget_filter(struct whisper_context *ctx, struct whisper_state *state,
                          const whisper_token_data *tokens, int n_tokens, float *logits, void *user_data) {
    struct token_budget *b = (struct token_budget *) user_data;
    if (n_tokens < b->budget) return;
    const int eot = whisper_token_eot(ctx);
    const int nv = whisper_n_vocab(ctx);
    for (int i = 0; i < nv; i++) if (i != eot) logits[i] = -INFINITY;
}

JNIEXPORT jlong JNICALL
Java_ee_kirjuta_offline_engine_WhisperNative_nativeInit(JNIEnv *env, jclass clazz, jstring path) {
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    struct whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    cp.flash_attn = true;
    struct whisper_context *ctx = whisper_init_from_file_with_params(p, cp);
    LOGI("init %s -> %p", p, (void *) ctx);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return (jlong) ctx;
}

// Keeletuvastuse eraldi olek (exp_n_audio_ctx 300 = esimesed 6 s → kiire), nagu Maci kw_detect_et_en.
static struct whisper_state *g_dstate = NULL;
static struct whisper_context *g_dctx = NULL;

JNIEXPORT void JNICALL
Java_ee_kirjuta_offline_engine_WhisperNative_nativeFree(JNIEnv *env, jclass clazz, jlong ptr) {
    if (!ptr) return;
    if (g_dstate && g_dctx == (struct whisper_context *) ptr) {
        whisper_free_state(g_dstate); g_dstate = NULL; g_dctx = NULL;
    }
    whisper_free((struct whisper_context *) ptr);
}

// Tagastab [p_et, p_en] või null. Kasutab kuni 6 s heli algusest.
JNIEXPORT jfloatArray JNICALL
Java_ee_kirjuta_offline_engine_WhisperNative_nativeDetect(JNIEnv *env, jclass clazz, jlong ptr, jfloatArray audio, jint threads) {
    struct whisper_context *ctx = (struct whisper_context *) ptr;
    if (!ctx) return NULL;
    if (g_dstate && g_dctx != ctx) { whisper_free_state(g_dstate); g_dstate = NULL; }
    if (!g_dstate) {
        g_dstate = whisper_init_state(ctx);
        if (!g_dstate) return NULL;
        g_dctx = ctx;
        // whisper_full seab oleku kodeerija akna (audio_ctx); tuvastus kasutab seda edaspidi
        struct whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        p.n_threads = threads;
        p.language = "et";
        p.no_context = true;
        p.print_realtime = false; p.print_progress = false; p.print_timestamps = false; p.print_special = false;
        p.audio_ctx = 300;
        static float zeros[16000];
        whisper_full_with_state(ctx, g_dstate, p, zeros, 16000);
    }
    const jsize total = (*env)->GetArrayLength(env, audio);
    const int maxn = 16000 * 6;
    const int n = total > maxn ? maxn : total;
    if (n <= 0) return NULL;
    jfloat *data = (*env)->GetFloatArrayElements(env, audio, NULL);
    const int rc = whisper_pcm_to_mel_with_state(ctx, g_dstate, data, n, threads);
    (*env)->ReleaseFloatArrayElements(env, audio, data, JNI_ABORT);
    if (rc != 0) return NULL;
    const int nl = whisper_lang_max_id() + 1;
    float *probs = calloc(nl, sizeof(float));
    const int id = whisper_lang_auto_detect_with_state(ctx, g_dstate, 0, threads, probs);
    jfloatArray out = NULL;
    if (id >= 0) {
        float r[2] = { probs[whisper_lang_id("et")], probs[whisper_lang_id("en")] };
        out = (*env)->NewFloatArray(env, 2);
        (*env)->SetFloatArrayRegion(env, out, 0, 2, r);
    }
    free(probs);
    return out;
}

// Tagastab UTF-8 baidid (mitte jstring), et poolikud mitmebaidised märgid ei kukutaks JNI-d.
JNIEXPORT jbyteArray JNICALL
Java_ee_kirjuta_offline_engine_WhisperNative_nativeTranscribe(JNIEnv *env, jclass clazz, jlong ptr,
                                                             jfloatArray audio, jint threads, jint audio_ctx, jstring lang, jint beam, jboolean single_pass,
                                                             jint max_tokens, jfloat temp_inc, jfloat no_speech_thold) {
    struct whisper_context *ctx = (struct whisper_context *) ptr;
    if (!ctx) return NULL;
    const jsize n = (*env)->GetArrayLength(env, audio);
    jfloat *data = (*env)->GetFloatArrayElements(env, audio, NULL);

    struct whisper_full_params p = whisper_full_default_params(beam > 1 ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    if (beam > 1) {
        p.beam_search.beam_size = beam;
        p.greedy.best_of = beam;
    }
    p.n_threads = threads;
    char lang_buf[8] = "et";
    const char *l = (*env)->GetStringUTFChars(env, lang, NULL);
    strncpy(lang_buf, l, sizeof(lang_buf) - 1);
    (*env)->ReleaseStringUTFChars(env, lang, l);
    p.language = lang_buf;
    p.translate = false;
    p.no_context = true;
    p.no_timestamps = false;
    p.temperature_inc = temp_inc; // 0 = ilma temperatuuri-kordusteta: ennustatav kiirus
    p.single_segment = false;
    p.print_realtime = false;
    p.print_progress = false;
    p.print_timestamps = false;
    p.print_special = false;
    p.suppress_blank = true;
    p.audio_ctx = audio_ctx;
    if (no_speech_thold > 0) p.no_speech_thold = no_speech_thold; // > 1 = akent ei visata kunagi "vaikuseks"
    int encodes = 0;
    if (single_pass) {
        p.encoder_begin_callback = only_first_encode;
        p.encoder_begin_callback_user_data = &encodes;
    }

    p.abort_callback = abort_cb;
    p.abort_callback_user_data = NULL;
    struct token_budget budget = { max_tokens };
    if (max_tokens > 0) {
        p.logits_filter_callback = budget_filter;
        p.logits_filter_callback_user_data = &budget;
    }

    const int rc = whisper_full(ctx, p, data, n);
    (*env)->ReleaseFloatArrayElements(env, audio, data, JNI_ABORT);
    if (rc != 0) {
        LOGI("whisper_full failed: %d", rc);
        return NULL;
    }

    size_t cap = 1024, len = 0;
    char *buf = malloc(cap);
    const int ns = whisper_full_n_segments(ctx);
    // Väljund: "t0_ms\tt1_ms\ttekst\n" iga lõigu kohta
    for (int i = 0; i < ns; i++) {
        char head[48];
        const int hl = snprintf(head, sizeof(head), "%lld\t%lld\t",
                                (long long) whisper_full_get_segment_t0(ctx, i) * 10,
                                (long long) whisper_full_get_segment_t1(ctx, i) * 10);
        const char *t = whisper_full_get_segment_text(ctx, i);
        const size_t tl = strlen(t) + hl + 1;
        if (len + tl + 1 > cap) {
            while (len + tl + 1 > cap) cap *= 2;
            buf = realloc(buf, cap);
        }
        memcpy(buf + len, head, hl);
        len += hl;
        for (const char *c = t; *c; c++) buf[len++] = (*c == '\n' || *c == '\t') ? ' ' : *c;
        buf[len++] = '\n';
    }
    jbyteArray out = (*env)->NewByteArray(env, (jsize) len);
    (*env)->SetByteArrayRegion(env, out, 0, (jsize) len, (const jbyte *) buf);
    free(buf);
    return out;
}

JNIEXPORT jstring JNICALL
Java_ee_kirjuta_offline_engine_WhisperNative_nativeSystemInfo(JNIEnv *env, jclass clazz) {
    return (*env)->NewStringUTF(env, whisper_print_system_info());
}
