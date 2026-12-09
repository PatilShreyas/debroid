#include <jni.h>
#include <algorithm>
#include "jvmti_min.h"
#include <android/log.h>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <string>
#include <utility>
#include <vector>
#include <fstream>
#include <sstream>
#include <thread>
#include <unistd.h>

#define TAG "debroid-hotreload"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct ClassPayload {
    std::string binary_name;
    std::string dex_path;
    bool is_d8_synthetic;
};

struct StaticFieldUpdate {
    std::string class_name;
    std::string field_name;
    std::string descriptor;
    std::string value;
};

bool contains_int(const std::vector<jint>& vec, jint val) {
    for (jint v : vec) {
        if (v == val) return true;
    }
    return false;
}

bool contains_str(const std::vector<std::string>& vec, const std::string& val) {
    for (const auto& s : vec) {
        if (s == val) return true;
    }
    return false;
}

std::string decode_hex_string(const std::string& raw) {
    if (raw.rfind("HEX:", 0) != 0) return raw;
    std::string hex = raw.substr(4);
    std::string out;
    out.reserve(hex.size() / 2);
    for (size_t i = 0; i + 1 < hex.size(); i += 2) {
        char byte_str[3] = {hex[i], hex[i + 1], '\0'};
        char* end_ptr = nullptr;
        unsigned long val = strtoul(byte_str, &end_ptr, 16);
        if (end_ptr != byte_str + 2) break;
        out.push_back(static_cast<char>(val));
    }
    return out;
}

void apply_static_field_update(JNIEnv* env, jclass target_cls, const StaticFieldUpdate& u) {
    if (!env || !target_cls || u.field_name.empty() || u.descriptor.empty()) return;
    jfieldID fid = env->GetStaticFieldID(target_cls, u.field_name.c_str(), u.descriptor.c_str());
    if (env->ExceptionCheck() || !fid) {
        env->ExceptionClear();
        return;
    }
    const std::string& desc = u.descriptor;
    if (desc == "I") {
        jint v = static_cast<jint>(strtol(u.value.c_str(), nullptr, 10));
        env->SetStaticIntField(target_cls, fid, v);
    } else if (desc == "Z") {
        jboolean v = (strtol(u.value.c_str(), nullptr, 10) != 0) ? JNI_TRUE : JNI_FALSE;
        env->SetStaticBooleanField(target_cls, fid, v);
    } else if (desc == "B") {
        jbyte v = static_cast<jbyte>(strtol(u.value.c_str(), nullptr, 10));
        env->SetStaticByteField(target_cls, fid, v);
    } else if (desc == "S") {
        jshort v = static_cast<jshort>(strtol(u.value.c_str(), nullptr, 10));
        env->SetStaticShortField(target_cls, fid, v);
    } else if (desc == "C") {
        jchar v = static_cast<jchar>(strtol(u.value.c_str(), nullptr, 10));
        env->SetStaticCharField(target_cls, fid, v);
    } else if (desc == "J") {
        jlong v = static_cast<jlong>(strtoll(u.value.c_str(), nullptr, 10));
        env->SetStaticLongField(target_cls, fid, v);
    } else if (desc == "F") {
        jfloat v = strtof(u.value.c_str(), nullptr);
        env->SetStaticFloatField(target_cls, fid, v);
    } else if (desc == "D") {
        jdouble v = strtod(u.value.c_str(), nullptr);
        env->SetStaticDoubleField(target_cls, fid, v);
    } else if (desc == "Ljava/lang/String;") {
        std::string decoded = decode_hex_string(u.value);
        jstring jval = env->NewStringUTF(decoded.c_str());
        if (!env->ExceptionCheck() && jval) {
            env->SetStaticObjectField(target_cls, fid, jval);
            env->DeleteLocalRef(jval);
        }
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else {
        LOGI("Updated static field %s.%s (%s)", u.class_name.c_str(), u.field_name.c_str(), desc.c_str());
    }
}

void write_result(const std::string& path, const std::string& content) {
    std::string tmp_path = path + ".tmp";
    FILE* fp = fopen(tmp_path.c_str(), "w");
    if (fp) {
        fputs(content.c_str(), fp);
        fflush(fp);
        fclose(fp);
        rename(tmp_path.c_str(), path.c_str());
        LOGI("Wrote result to %s: %s", path.c_str(), content.c_str());
    } else {
        LOGE("Failed to open result file %s for writing", path.c_str());
    }
}

jclass load_app_class(JNIEnv* env, jobject class_loader, jmethodID load_class_mid, const char* dot_name) {
    if (!class_loader || !load_class_mid) return nullptr;
    jstring jname = env->NewStringUTF(dot_name);
    jclass cls = static_cast<jclass>(env->CallObjectMethod(class_loader, load_class_mid, jname));
    env->DeleteLocalRef(jname);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return cls;
}

bool matches_any_prefix(const char* cname, const std::vector<std::string>& prefixes) {
    if (!cname) return false;
    if (prefixes.empty()) return true;
    for (const auto& prefix : prefixes) {
        size_t plen = prefix.size();
        if (strncmp(cname, prefix.c_str(), plen) == 0) {
            char next = cname[plen];
            if (next == '\0' || next == '$') {
                return true;
            }
        }
    }
    return false;
}

std::string strip_hr_suffix(const std::string& input) {
    std::string out;
    out.reserve(input.size());
    size_t i = 0;
    while (i < input.size()) {
        if (i + 3 < input.size() &&
            input[i] == '$' &&
            input[i + 1] == 'h' &&
            input[i + 2] == 'r' &&
            input[i + 3] >= '0' && input[i + 3] <= '9') {
            i += 3;
            while (i < input.size() && input[i] >= '0' && input[i] <= '9') {
                i++;
            }
        } else {
            out.push_back(input[i]);
            i++;
        }
    }
    return out;
}

bool is_framework_class_name(const char* cname) {
    if (!cname) return true;
    return (strncmp(cname, "androidx.", 9) == 0) ||
           (strncmp(cname, "android.", 8) == 0) ||
           (strncmp(cname, "java.", 5) == 0) ||
           (strncmp(cname, "javax.", 6) == 0) ||
           (strncmp(cname, "jdk.", 4) == 0) ||
           (strncmp(cname, "kotlin.", 7) == 0) ||
           (strncmp(cname, "kotlinx.", 8) == 0) ||
           (strncmp(cname, "dalvik.", 7) == 0) ||
           (strncmp(cname, "com.android.", 12) == 0) ||
           (strncmp(cname, "com.google.android.material.", 28) == 0) ||
           (strncmp(cname, "org.jetbrains.", 14) == 0) ||
           (strncmp(cname, "sun.", 4) == 0);
}

bool is_compose_framework_file(const std::string& fname) {
    return fname == "Composer.kt" ||
           fname == "ComposableLambda.kt" ||
           fname == "ComposableLambda.jvm.kt" ||
           fname == "Recomposer.kt" ||
           fname == "Composition.kt" ||
           fname == "SlotTable.kt" ||
           fname == "Unknown Source";
}

std::string extract_app_location_from_diagnostic_msg(const std::string& msg) {
    // Parse Compose DiagnosticComposeException lines such as:
    //   at CatalogScreen (CatalogScreen.kt:47)
    std::istringstream iss(msg);
    std::string line;
    while (std::getline(iss, line)) {
        size_t open_p = line.rfind('(');
        size_t close_p = (open_p != std::string::npos) ? line.find(')', open_p + 1) : std::string::npos;
        if (open_p == std::string::npos || close_p == std::string::npos || close_p <= open_p + 1) continue;
        std::string inside = line.substr(open_p + 1, close_p - open_p - 1);
        size_t colon = inside.rfind(':');
        if (colon == std::string::npos || colon == 0 || colon + 1 >= inside.size()) continue;
        std::string fname = strip_hr_suffix(inside.substr(0, colon));
        std::string line_str = inside.substr(colon + 1);
        bool all_digits = !line_str.empty();
        for (char c : line_str) {
            if (c < '0' || c > '9') { all_digits = false; break; }
        }
        if (all_digits && !is_compose_framework_file(fname)) {
            return fname + ":" + line_str;
        }
    }
    return "";
}

std::string sanitize_single_line(const std::string& raw) {
    std::string out;
    out.reserve(raw.size() + 16);
    std::istringstream iss(raw);
    std::string line;
    bool first = true;
    while (std::getline(iss, line)) {
        size_t start = 0;
        while (start < line.size() && (line[start] == ' ' || line[start] == '\t' || line[start] == '\r')) {
            start++;
        }
        size_t end = line.size();
        while (end > start && (line[end - 1] == ' ' || line[end - 1] == '\t' || line[end - 1] == '\r')) {
            end--;
        }
        if (end > start) {
            if (!first) {
                out += " | ";
            }
            out.append(line, start, end - start);
            first = false;
        }
    }
    return out;
}

std::string jstring_to_std_string(JNIEnv* env, jstring jstr) {
    if (!env || !jstr) return "";
    const char* chars = env->GetStringUTFChars(jstr, nullptr);
    if (!chars) return "";
    std::string res(chars);
    env->ReleaseStringUTFChars(jstr, chars);
    return res;
}

std::string format_java_throwable(
    JNIEnv* env,
    jthrowable throwable,
    const std::vector<std::string>& redefined_prefixes
) {
    if (!env || !throwable) return "";

    jclass throwable_cls = env->FindClass("java/lang/Throwable");
    jclass class_cls = env->FindClass("java/lang/Class");
    jclass ste_cls = env->FindClass("java/lang/StackTraceElement");
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!throwable_cls || !class_cls || !ste_cls) {
        if (throwable_cls) env->DeleteLocalRef(throwable_cls);
        if (class_cls) env->DeleteLocalRef(class_cls);
        if (ste_cls) env->DeleteLocalRef(ste_cls);
        return "";
    }

    jmethodID get_cause_mid = env->GetMethodID(throwable_cls, "getCause", "()Ljava/lang/Throwable;");
    jmethodID get_suppressed_mid = env->GetMethodID(throwable_cls, "getSuppressed", "()[Ljava/lang/Throwable;");
    jmethodID get_msg_mid = env->GetMethodID(throwable_cls, "getMessage", "()Ljava/lang/String;");
    jmethodID get_stack_mid = env->GetMethodID(throwable_cls, "getStackTrace", "()[Ljava/lang/StackTraceElement;");
    jmethodID get_simple_name_mid = env->GetMethodID(class_cls, "getSimpleName", "()Ljava/lang/String;");
    jmethodID get_name_mid = env->GetMethodID(class_cls, "getName", "()Ljava/lang/String;");
    jmethodID ste_class_mid = env->GetMethodID(ste_cls, "getClassName", "()Ljava/lang/String;");
    jmethodID ste_file_mid = env->GetMethodID(ste_cls, "getFileName", "()Ljava/lang/String;");
    jmethodID ste_line_mid = env->GetMethodID(ste_cls, "getLineNumber", "()I");
    if (env->ExceptionCheck()) env->ExceptionClear();

    // Collect full cause chain + suppressed throwables (BFS, deduped, bounded at 16)
    std::vector<jthrowable> chain_throwables;
    std::vector<jthrowable> suppressed_throwables;
    auto already_seen = [&](jthrowable candidate) -> bool {
        for (jthrowable t : chain_throwables) {
            if (env->IsSameObject(t, candidate)) return true;
        }
        for (jthrowable t : suppressed_throwables) {
            if (env->IsSameObject(t, candidate)) return true;
        }
        return false;
    };

    jthrowable cursor = static_cast<jthrowable>(env->NewLocalRef(throwable));
    while (cursor && chain_throwables.size() < 8) {
        chain_throwables.push_back(cursor);
        if (!get_cause_mid) break;
        jthrowable cause = static_cast<jthrowable>(env->CallObjectMethod(cursor, get_cause_mid));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            cause = nullptr;
        }
        if (!cause || already_seen(cause)) {
            if (cause) env->DeleteLocalRef(cause);
            break;
        }
        cursor = cause;
    }

    // Gather suppressed throwables across the entire cause chain (e.g., Compose DiagnosticComposeException)
    if (get_suppressed_mid) {
        size_t total_cap = 16;
        for (size_t idx = 0; idx < chain_throwables.size() && (chain_throwables.size() + suppressed_throwables.size()) < total_cap; idx++) {
            jobjectArray sup_arr = static_cast<jobjectArray>(env->CallObjectMethod(chain_throwables[idx], get_suppressed_mid));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                sup_arr = nullptr;
            }
            if (sup_arr) {
                jsize s_len = env->GetArrayLength(sup_arr);
                for (jsize s = 0; s < s_len && (chain_throwables.size() + suppressed_throwables.size()) < total_cap; s++) {
                    jthrowable sup = static_cast<jthrowable>(env->GetObjectArrayElement(sup_arr, s));
                    if (env->ExceptionCheck() || !sup) {
                        env->ExceptionClear();
                        continue;
                    }
                    if (!already_seen(sup)) {
                        suppressed_throwables.push_back(sup);
                    } else {
                        env->DeleteLocalRef(sup);
                    }
                }
                env->DeleteLocalRef(sup_arr);
            }
        }
    }

    // Use the deepest cause in the primary cause chain for the exception class & message
    jthrowable primary = chain_throwables.back();
    jclass exc_cls = env->GetObjectClass(primary);
    std::string exc_name;
    if (exc_cls) {
        if (get_simple_name_mid) {
            jstring jsimple = static_cast<jstring>(env->CallObjectMethod(exc_cls, get_simple_name_mid));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                jsimple = nullptr;
            }
            if (jsimple) {
                exc_name = jstring_to_std_string(env, jsimple);
                env->DeleteLocalRef(jsimple);
            }
        }
        if (exc_name.empty() && get_name_mid) {
            jstring jfull = static_cast<jstring>(env->CallObjectMethod(exc_cls, get_name_mid));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                jfull = nullptr;
            }
            if (jfull) {
                std::string full = jstring_to_std_string(env, jfull);
                env->DeleteLocalRef(jfull);
                size_t sep = full.find_last_of(".$");
                exc_name = (sep != std::string::npos) ? full.substr(sep + 1) : full;
            }
        }
        env->DeleteLocalRef(exc_cls);
    }
    if (exc_name.empty()) {
        exc_name = "RuntimeException";
    }

    std::string exc_msg;
    if (get_msg_mid) {
        jstring jmsg = static_cast<jstring>(env->CallObjectMethod(primary, get_msg_mid));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            jmsg = nullptr;
        }
        if (jmsg) {
            exc_msg = sanitize_single_line(jstring_to_std_string(env, jmsg));
            env->DeleteLocalRef(jmsg);
        }
    }

    // Search throwables in priority order: deepest cause -> outer causes -> suppressed throwables
    std::vector<jthrowable> search_order;
    for (auto it = chain_throwables.rbegin(); it != chain_throwables.rend(); ++it) {
        search_order.push_back(*it);
    }
    for (jthrowable sup : suppressed_throwables) {
        search_order.push_back(sup);
    }

    std::string best_redefined_loc;
    std::string best_app_loc;
    std::string diagnostic_loc;

    if (get_stack_mid && ste_class_mid && ste_file_mid && ste_line_mid) {
        for (jthrowable cand : search_order) {
            jobjectArray frames = static_cast<jobjectArray>(env->CallObjectMethod(cand, get_stack_mid));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                frames = nullptr;
            }
            if (frames) {
                jsize len = env->GetArrayLength(frames);
                for (jsize i = 0; i < len; i++) {
                    jobject frame = env->GetObjectArrayElement(frames, i);
                    if (env->ExceptionCheck() || !frame) {
                        env->ExceptionClear();
                        continue;
                    }
                    jstring jcname = static_cast<jstring>(env->CallObjectMethod(frame, ste_class_mid));
                    if (env->ExceptionCheck()) { env->ExceptionClear(); jcname = nullptr; }
                    jstring jfname = static_cast<jstring>(env->CallObjectMethod(frame, ste_file_mid));
                    if (env->ExceptionCheck()) { env->ExceptionClear(); jfname = nullptr; }
                    jint line = env->CallIntMethod(frame, ste_line_mid);
                    if (env->ExceptionCheck()) { env->ExceptionClear(); line = -1; }

                    std::string cname = strip_hr_suffix(jstring_to_std_string(env, jcname));
                    std::string fname = strip_hr_suffix(jstring_to_std_string(env, jfname));
                    if (jcname) env->DeleteLocalRef(jcname);
                    if (jfname) env->DeleteLocalRef(jfname);
                    env->DeleteLocalRef(frame);

                    if (!fname.empty() && line > 0 && !is_compose_framework_file(fname)) {
                        std::string loc = fname + ":" + std::to_string(line);
                        if (!redefined_prefixes.empty() &&
                            matches_any_prefix(cname.c_str(), redefined_prefixes) &&
                            best_redefined_loc.empty()) {
                            best_redefined_loc = loc;
                            break;
                        }
                        if (!is_framework_class_name(cname.c_str()) && best_app_loc.empty()) {
                            best_app_loc = loc;
                        }
                    }
                }
                env->DeleteLocalRef(frames);
            }
            if (!best_redefined_loc.empty()) break;
        }
    }

    // Fallback for Compose DiagnosticComposeException whose trace is stored in getMessage()
    if (best_redefined_loc.empty() && best_app_loc.empty() && get_msg_mid) {
        for (jthrowable sup : suppressed_throwables) {
            jstring jmsg = static_cast<jstring>(env->CallObjectMethod(sup, get_msg_mid));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                jmsg = nullptr;
            }
            if (jmsg) {
                std::string raw_sup = jstring_to_std_string(env, jmsg);
                env->DeleteLocalRef(jmsg);
                std::string parsed = extract_app_location_from_diagnostic_msg(raw_sup);
                if (!parsed.empty()) {
                    diagnostic_loc = parsed;
                    break;
                }
            }
        }
    }

    for (jthrowable t : chain_throwables) env->DeleteLocalRef(t);
    for (jthrowable t : suppressed_throwables) env->DeleteLocalRef(t);
    env->DeleteLocalRef(throwable_cls);
    env->DeleteLocalRef(class_cls);
    env->DeleteLocalRef(ste_cls);

    // Never fall back to a framework frame; omit location if no app frame exists.
    std::string chosen_loc = !best_redefined_loc.empty()
        ? best_redefined_loc
        : (!best_app_loc.empty() ? best_app_loc : diagnostic_loc);

    std::string formatted = exc_msg.empty() ? exc_name : (exc_name + ": " + exc_msg);
    if (!chosen_loc.empty()) {
        formatted += " (" + chosen_loc + ")";
    }
    return sanitize_single_line(formatted);
}

bool inspect_app_cached_lambda(
    JNIEnv* env,
    jobject elem,
    jclass class_cls,
    jmethodID get_name_mid,
    jclass composable_lambda_cls,
    jfieldID block_fid,
    jclass kotlin_func_cls,
    const std::vector<std::string>& redefined_prefixes,
    bool* out_matches_redefined
) {
    if (out_matches_redefined) *out_matches_redefined = false;
    if (!elem || !class_cls || !get_name_mid) return false;

    jobject target = elem;
    bool is_composable_lambda = false;
    if (composable_lambda_cls && env->IsInstanceOf(elem, composable_lambda_cls)) {
        is_composable_lambda = true;
        if (block_fid) {
            target = env->GetObjectField(elem, block_fid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                target = nullptr;
            }
        }
        if (!target) {
            if (out_matches_redefined) *out_matches_redefined = true;
            return true;
        }
    }

    bool is_kotlin_func = kotlin_func_cls && env->IsInstanceOf(target, kotlin_func_cls);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        is_kotlin_func = false;
    }

    jclass target_cls = env->GetObjectClass(target);
    if (target != elem) {
        env->DeleteLocalRef(target);
    }
    if (!target_cls) return false;

    jstring jname = static_cast<jstring>(env->CallObjectMethod(target_cls, get_name_mid));
    env->DeleteLocalRef(target_cls);
    if (env->ExceptionCheck() || !jname) {
        env->ExceptionClear();
        return false;
    }

    const char* cname = env->GetStringUTFChars(jname, nullptr);
    bool is_app_lambda = false;
    if (cname) {
        bool is_framework = (strncmp(cname, "androidx.", 9) == 0) ||
                            (strncmp(cname, "java.", 5) == 0) ||
                            (strncmp(cname, "kotlin.", 7) == 0) ||
                            (strncmp(cname, "kotlinx.", 8) == 0) ||
                            (strncmp(cname, "android.", 8) == 0);
        if (!is_framework) {
            if (is_composable_lambda ||
                is_kotlin_func ||
                strstr(cname, "$$ExternalSynthetic") != nullptr ||
                strstr(cname, "$lambda") != nullptr ||
                strstr(cname, "$Lambda") != nullptr) {
                is_app_lambda = true;
                if (out_matches_redefined) {
                    *out_matches_redefined = matches_any_prefix(cname, redefined_prefixes);
                }
            }
        }
        env->ReleaseStringUTFChars(jname, cname);
    }
    env->DeleteLocalRef(jname);
    return is_app_lambda;
}

jint resolve_anchor_group_index(
    JNIEnv* env,
    jobject anc,
    jobject slot_table,
    jmethodID st_anchor_index_mid,
    jmethodID to_index_mid,
    jint groups_size
) {
    if (!anc) return -1;
    if (st_anchor_index_mid && slot_table) {
        jint idx = env->CallIntMethod(slot_table, st_anchor_index_mid, anc);
        if (!env->ExceptionCheck()) {
            return idx;
        }
        env->ExceptionClear();
    }
    if (to_index_mid && slot_table) {
        jint idx = env->CallIntMethod(anc, to_index_mid, slot_table);
        if (!env->ExceptionCheck()) {
            return idx;
        }
        env->ExceptionClear();
    }
    jclass anc_runtime_cls = env->GetObjectClass(anc);
    if (!anc_runtime_cls) return -1;
    jfieldID loc_fid = env->GetFieldID(anc_runtime_cls, "location", "I");
    if (env->ExceptionCheck()) env->ExceptionClear();
    jint idx = -1;
    if (loc_fid) {
        jint loc = env->GetIntField(anc, loc_fid);
        if (!env->ExceptionCheck() && loc != INT32_MIN) {
            idx = (loc >= 0) ? loc : (groups_size + loc);
        } else {
            env->ExceptionClear();
        }
    }
    env->DeleteLocalRef(anc_runtime_cls);
    return idx;
}

struct CompositionRefresh {
    bool matched = false;
    int reset_groups = 0;
    int cleared_lambdas = 0;
};

CompositionRefresh refresh_composition_slots(
    JNIEnv* env,
    jobject class_loader,
    jmethodID load_class_mid,
    jobject comp,
    jclass comp_cls,
    jobject empty_slot_obj,
    jclass class_cls,
    jmethodID get_name_mid,
    jclass composable_lambda_cls,
    jfieldID block_fid,
    jclass kotlin_func_cls,
    const std::vector<std::string>& redefined_prefixes,
    const std::vector<jint>& reset_scope_keys,
    const std::vector<std::string>& reset_scope_classes,
    const std::vector<jint>& changed_scope_keys,
    const std::vector<std::string>& invalidate_all_scope_classes
) {
    CompositionRefresh result;
    if (!comp || !comp_cls) return result;

    jfieldID slot_table_fid = env->GetFieldID(comp_cls, "slotTable", "Landroidx/compose/runtime/SlotTable;");
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!slot_table_fid) {
        slot_table_fid = env->GetFieldID(comp_cls, "slotStorage", "Landroidx/compose/runtime/SlotStorage;");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (!slot_table_fid) return result;

    jobject slot_table = env->GetObjectField(comp, slot_table_fid);
    if (env->ExceptionCheck() || !slot_table) {
        env->ExceptionClear();
        return result;
    }

    jclass st_cls = env->GetObjectClass(slot_table);
    jmethodID get_slots_mid = st_cls ? env->GetMethodID(st_cls, "getSlots", "()[Ljava/lang/Object;") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jobjectArray slots = get_slots_mid
        ? static_cast<jobjectArray>(env->CallObjectMethod(slot_table, get_slots_mid))
        : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        slots = nullptr;
    }
    if (!slots && st_cls) {
        jfieldID slots_fid = env->GetFieldID(st_cls, "slots", "[Ljava/lang/Object;");
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (slots_fid) {
            slots = static_cast<jobjectArray>(env->GetObjectField(slot_table, slots_fid));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                slots = nullptr;
            }
        }
    }

    jfieldID groups_fid = st_cls ? env->GetFieldID(st_cls, "groups", "[I") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jfieldID groups_size_fid = st_cls ? env->GetFieldID(st_cls, "groupsSize", "I") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jfieldID slots_size_fid = st_cls ? env->GetFieldID(st_cls, "slotsSize", "I") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jmethodID st_anchor_index_mid = st_cls
        ? env->GetMethodID(st_cls, "anchorIndex", "(Landroidx/compose/runtime/Anchor;)I")
        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jint groups_size = (groups_size_fid && slot_table) ? env->GetIntField(slot_table, groups_size_fid) : 0;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        groups_size = 0;
    }
    jint slots_size = (slots_size_fid && slot_table) ? env->GetIntField(slot_table, slots_size_fid) : 0;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        slots_size = 0;
    }

    jclass recompose_scope_cls = load_app_class(
        env,
        class_loader,
        load_class_mid,
        "androidx.compose.runtime.RecomposeScopeImpl"
    );
    jfieldID scope_block_fid = recompose_scope_cls
        ? env->GetFieldID(recompose_scope_cls, "block", "Lkotlin/jvm/functions/Function2;")
        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jfieldID scope_anchor_fid = recompose_scope_cls
        ? env->GetFieldID(recompose_scope_cls, "anchor", "Landroidx/compose/runtime/Anchor;")
        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jfieldID lambda_key_fid = composable_lambda_cls
        ? env->GetFieldID(composable_lambda_cls, "key", "I")
        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jclass anchor_cls = load_app_class(
        env,
        class_loader,
        load_class_mid,
        "androidx.compose.runtime.Anchor"
    );
    jmethodID to_index_mid = anchor_cls
        ? env->GetMethodID(anchor_cls, "toIndexFor", "(Landroidx/compose/runtime/SlotTable;)I")
        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jintArray groups_arr = (groups_fid && groups_size > 0)
        ? static_cast<jintArray>(env->GetObjectField(slot_table, groups_fid))
        : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        groups_arr = nullptr;
    }
    jint* g_ptr = groups_arr ? env->GetIntArrayElements(groups_arr, nullptr) : nullptr;

    bool has_fine_grained = !changed_scope_keys.empty() || !invalidate_all_scope_classes.empty();
    std::vector<jint> mounted_reset_keys = reset_scope_keys;
    std::vector<jint> changed_scope_groups;
    // For raw Kotlin lambdas, a class match alone can come from an unchanged sibling
    // in a redefined singleton holder. Use the enclosing scope if we have a finer diff.
    std::vector<std::pair<jsize, bool>> cached_lambda_slots;

    if (slots) {
        jsize len = env->GetArrayLength(slots);
        if (slots_size <= 0 || slots_size > len) {
            slots_size = len;
        }
        for (jsize k = 0; k < slots_size; k++) {
            jobject elem = env->GetObjectArrayElement(slots, k);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                continue;
            }
            if (!elem) continue;
            if (recompose_scope_cls && scope_block_fid && scope_anchor_fid &&
                env->IsInstanceOf(elem, recompose_scope_cls)) {
                jobject anc = env->GetObjectField(elem, scope_anchor_fid);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    anc = nullptr;
                }
                jint g_idx = anc
                    ? resolve_anchor_group_index(env, anc, slot_table, st_anchor_index_mid, to_index_mid, groups_size)
                    : -1;
                if (anc) env->DeleteLocalRef(anc);
                // On cold initial composition, Compose leaves RecomposeScopeImpl.anchor == null
                // whenever no State was read directly in that restart group's body (e.g. only read
                // inside child LazyColumn/Scaffold lambdas). Fall back to finding the owning group
                // from SlotTable.groups' dataAnchor ranges [slot_start, slot_end).
                if (g_idx < 0 && g_ptr && groups_size > 0) {
                    for (jint g = groups_size - 1; g >= 0; g--) {
                        jint g_slot_start = g_ptr[g * 5 + 4];
                        jint g_slot_end = (g + 1 < groups_size) ? g_ptr[(g + 1) * 5 + 4] : slots_size;
                        if (k >= g_slot_start && k < g_slot_end) {
                            g_idx = g;
                            break;
                        }
                    }
                }
                jobject blk = env->GetObjectField(elem, scope_block_fid);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    blk = nullptr;
                }
                bool matches_redefined = false;
                if (blk && g_idx >= 0 && inspect_app_cached_lambda(
                        env, blk, class_cls, get_name_mid, composable_lambda_cls, block_fid, kotlin_func_cls,
                        redefined_prefixes, &matches_redefined)) {
                    bool matches_unscoped_class = false;
                    if (!invalidate_all_scope_classes.empty()) {
                        inspect_app_cached_lambda(
                            env, blk, class_cls, get_name_mid, composable_lambda_cls, block_fid, kotlin_func_cls,
                            invalidate_all_scope_classes, &matches_unscoped_class
                        );
                    }
                    bool matches_reset = false;
                    if (!reset_scope_classes.empty()) {
                        inspect_app_cached_lambda(
                            env, blk, class_cls, get_name_mid, composable_lambda_cls, block_fid, kotlin_func_cls,
                            reset_scope_classes, &matches_reset
                        );
                    }
                    bool matches_changed_lkey = false;
                    if (composable_lambda_cls && lambda_key_fid &&
                        env->IsInstanceOf(blk, composable_lambda_cls)) {
                        jint lkey = env->GetIntField(blk, lambda_key_fid);
                        if (!env->ExceptionCheck()) {
                            if (!matches_reset && !reset_scope_keys.empty() && contains_int(reset_scope_keys, lkey)) {
                                matches_reset = true;
                            }
                            if (!changed_scope_keys.empty() && contains_int(changed_scope_keys, lkey)) {
                                matches_changed_lkey = true;
                            }
                        } else {
                            env->ExceptionClear();
                        }
                    }
                    bool scope_changed = has_fine_grained
                        ? (matches_unscoped_class || matches_changed_lkey)
                        : matches_redefined;
                    if (scope_changed) changed_scope_groups.push_back(g_idx);
                    result.matched = result.matched || scope_changed || matches_reset;
                    if (matches_reset && g_ptr && g_idx < groups_size) {
                        jint key = g_ptr[g_idx * 5];
                        if (!contains_int(mounted_reset_keys, key)) mounted_reset_keys.push_back(key);
                    }
                }
                if (blk) env->DeleteLocalRef(blk);
            } else {
                bool matches_redefined = false;
                if (inspect_app_cached_lambda(
                        env, elem, class_cls, get_name_mid, composable_lambda_cls, block_fid,
                        kotlin_func_cls, redefined_prefixes, &matches_redefined) && matches_redefined) {
                    // A framework subcomposition may only expose a cached app lambda, with
                    // no matching restart key. Recompose it, and clear only identified caches.
                    result.matched = true;
                    bool matches_unscoped_class = false;
                    if (!invalidate_all_scope_classes.empty()) {
                        inspect_app_cached_lambda(
                            env, elem, class_cls, get_name_mid, composable_lambda_cls, block_fid, kotlin_func_cls,
                            invalidate_all_scope_classes, &matches_unscoped_class
                        );
                    }
                    bool known_key = lambda_key_fid && env->IsInstanceOf(elem, composable_lambda_cls);
                    bool matches_key = false;
                    if (known_key) {
                        jint key = env->GetIntField(elem, lambda_key_fid);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            known_key = false;
                        } else {
                            matches_key = contains_int(changed_scope_keys, key);
                        }
                    }
                    bool exact_match = !has_fine_grained || matches_unscoped_class || matches_key;
                    if (exact_match || !known_key) {
                        cached_lambda_slots.emplace_back(k, exact_match);
                    }
                }
            }
            env->DeleteLocalRef(elem);
        }
    }

    jmethodID reset_group = mounted_reset_keys.empty()
        ? nullptr
        : env->GetMethodID(comp_cls, "invalidateGroupsWithKey", "(I)V");
    if (env->ExceptionCheck()) env->ExceptionClear();

    // SlotTable groups are in preorder. Only count outermost matches because Compose
    // recreates their descendants along with them. Keep the old cached lambdas in those
    // groups until Compose disposes the entire subtree.
    std::vector<std::pair<jint, int>> resets;
    std::vector<std::pair<jint, jint>> reset_slot_ranges;
    std::vector<std::pair<jint, jint>> changed_slot_ranges;
    jint reset_end = 0;
    jint changed_end = 0;
    if (g_ptr) {
        for (jint group = 0; group < groups_size; group++) {
            const jint* entry = g_ptr + group * 5;
            jint key = entry[0];
            jint size = entry[3];
            if (size <= 0 || size > groups_size - group) continue;
            jint end = group + size;
            jint slot_end = end < groups_size ? g_ptr[end * 5 + 4] : slots_size;
            bool changed = contains_int(changed_scope_keys, key) || contains_int(changed_scope_groups, group);
            if (changed && group >= changed_end) {
                result.matched = true;
                changed_end = end;
                changed_slot_ranges.emplace_back(entry[4], slot_end);
            }
            if (group < reset_end || !contains_int(mounted_reset_keys, key)) continue;
            result.matched = true;
            if (!reset_group) {
                LOGI("Compose group %d could not be reset: invalidateGroupsWithKey is unavailable", key);
                continue;
            }
            reset_end = end;
            reset_slot_ranges.emplace_back(entry[4], slot_end);
            auto reset = std::find_if(resets.begin(), resets.end(), [key](const auto& item) {
                return item.first == key;
            });
            if (reset == resets.end()) {
                resets.emplace_back(key, 1);
            } else {
                reset->second++;
            }
        }
        env->ReleaseIntArrayElements(groups_arr, g_ptr, JNI_ABORT);
    }

    auto reset_range = reset_slot_ranges.begin();
    auto changed_range = changed_slot_ranges.begin();
    if (slots && empty_slot_obj) {
        for (const auto& cached : cached_lambda_slots) {
            jsize slot = cached.first;
            while (reset_range != reset_slot_ranges.end() && slot >= reset_range->second) ++reset_range;
            if (reset_range != reset_slot_ranges.end() && slot >= reset_range->first) continue;
            while (changed_range != changed_slot_ranges.end() && slot >= changed_range->second) ++changed_range;
            bool within_changed_scope = changed_range != changed_slot_ranges.end() && slot >= changed_range->first;
            if (!cached.second && !within_changed_scope) continue;
            env->SetObjectArrayElement(slots, slot, empty_slot_obj);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
            } else {
                result.cleared_lambdas++;
                result.matched = true;
            }
        }
    }

    for (const auto& reset : resets) {
        env->CallVoidMethod(comp, reset_group, reset.first);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            LOGE("Compose could not invalidate group key %d", reset.first);
        } else {
            result.reset_groups += reset.second;
            LOGI("Requested recreation of %d Compose group(s) with running key %d", reset.second, reset.first);
        }
    }

    if (groups_arr) env->DeleteLocalRef(groups_arr);
    if (slots) env->DeleteLocalRef(slots);
    if (recompose_scope_cls) env->DeleteLocalRef(recompose_scope_cls);
    if (anchor_cls) env->DeleteLocalRef(anchor_cls);
    if (st_cls) env->DeleteLocalRef(st_cls);
    env->DeleteLocalRef(slot_table);
    return result;
}

std::string extract_compose_recomposer_error(
    JNIEnv* env,
    jobject class_loader,
    jmethodID load_class_mid,
    const std::vector<std::string>& redefined_prefixes
) {
    if (!env || !class_loader || !load_class_mid) return "";

    jclass list_cls = env->FindClass("java/util/List");
    jmethodID size_mid = list_cls ? env->GetMethodID(list_cls, "size", "()I") : nullptr;
    jmethodID get_mid = list_cls ? env->GetMethodID(list_cls, "get", "(I)Ljava/lang/Object;") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!list_cls || !size_mid || !get_mid) {
        if (list_cls) env->DeleteLocalRef(list_cls);
        return "";
    }

    std::string formatted;

    // 1. Check HotReloaderKt.getCurrentCompositionErrors() / currentCompositionErrors() -> List<Pair<Throwable, Boolean>>
    jclass hot_reloader_kt = load_app_class(env, class_loader, load_class_mid, "androidx.compose.runtime.HotReloaderKt");
    if (hot_reloader_kt) {
        jmethodID get_errs_mid = env->GetStaticMethodID(hot_reloader_kt, "getCurrentCompositionErrors", "()Ljava/util/List;");
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (!get_errs_mid) {
            get_errs_mid = env->GetStaticMethodID(hot_reloader_kt, "currentCompositionErrors", "()Ljava/util/List;");
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        if (get_errs_mid) {
            jobject errs_list = env->CallStaticObjectMethod(hot_reloader_kt, get_errs_mid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                errs_list = nullptr;
            }
            if (errs_list) {
                jint sz = env->CallIntMethod(errs_list, size_mid);
                if (!env->ExceptionCheck() && sz > 0) {
                    jobject pair_obj = env->CallObjectMethod(errs_list, get_mid, 0);
                    if (!env->ExceptionCheck() && pair_obj) {
                        jclass pair_cls = env->GetObjectClass(pair_obj);
                        jmethodID first_mid = pair_cls ? env->GetMethodID(pair_cls, "getFirst", "()Ljava/lang/Object;") : nullptr;
                        if (env->ExceptionCheck()) env->ExceptionClear();
                        jobject cause_obj = first_mid ? env->CallObjectMethod(pair_obj, first_mid) : nullptr;
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            cause_obj = nullptr;
                        }
                        if (cause_obj) {
                            formatted = format_java_throwable(env, static_cast<jthrowable>(cause_obj), redefined_prefixes);
                            env->DeleteLocalRef(cause_obj);
                        }
                        if (pair_cls) env->DeleteLocalRef(pair_cls);
                        env->DeleteLocalRef(pair_obj);
                    } else {
                        env->ExceptionClear();
                    }
                } else {
                    env->ExceptionClear();
                }
                env->DeleteLocalRef(errs_list);
            }
        }
        env->DeleteLocalRef(hot_reloader_kt);
    }

    // 2. Fallback: Check HotReloader.Companion.getRecomposerErrors() / getCurrentErrors()
    if (formatted.empty()) {
        jclass hot_reloader_cls = load_app_class(env, class_loader, load_class_mid, "androidx.compose.runtime.HotReloader");
        if (hot_reloader_cls) {
            jfieldID companion_fid = env->GetStaticFieldID(
                hot_reloader_cls,
                "Companion",
                "Landroidx/compose/runtime/HotReloader$Companion;"
            );
            if (env->ExceptionCheck()) env->ExceptionClear();
            jobject companion_obj = companion_fid ? env->GetStaticObjectField(hot_reloader_cls, companion_fid) : nullptr;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                companion_obj = nullptr;
            }
            if (companion_obj) {
                jclass comp_cls = env->GetObjectClass(companion_obj);
                jmethodID get_rec_errs_mid = comp_cls
                    ? env->GetMethodID(comp_cls, "getRecomposerErrors", "()Ljava/util/List;")
                    : nullptr;
                if (env->ExceptionCheck()) env->ExceptionClear();
                if (!get_rec_errs_mid && comp_cls) {
                    get_rec_errs_mid = env->GetMethodID(comp_cls, "getCurrentErrors", "()Ljava/util/List;");
                    if (env->ExceptionCheck()) env->ExceptionClear();
                }
                if (get_rec_errs_mid) {
                    jobject errs_list = env->CallObjectMethod(companion_obj, get_rec_errs_mid);
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        errs_list = nullptr;
                    }
                    if (errs_list) {
                        jint sz = env->CallIntMethod(errs_list, size_mid);
                        if (!env->ExceptionCheck() && sz > 0) {
                            jobject err_info = env->CallObjectMethod(errs_list, get_mid, 0);
                            if (!env->ExceptionCheck() && err_info) {
                                jclass info_cls = env->GetObjectClass(err_info);
                                jmethodID cause_mid = info_cls
                                    ? env->GetMethodID(info_cls, "getCause", "()Ljava/lang/Throwable;")
                                    : nullptr;
                                if (env->ExceptionCheck()) env->ExceptionClear();
                                if (!cause_mid && info_cls) {
                                    cause_mid = env->GetMethodID(info_cls, "getCause", "()Ljava/lang/Exception;");
                                    if (env->ExceptionCheck()) env->ExceptionClear();
                                }
                                jobject cause_obj = cause_mid ? env->CallObjectMethod(err_info, cause_mid) : nullptr;
                                if (env->ExceptionCheck()) {
                                    env->ExceptionClear();
                                    cause_obj = nullptr;
                                }
                                if (cause_obj) {
                                    formatted = format_java_throwable(
                                        env,
                                        static_cast<jthrowable>(cause_obj),
                                        redefined_prefixes
                                    );
                                    env->DeleteLocalRef(cause_obj);
                                }
                                if (info_cls) env->DeleteLocalRef(info_cls);
                                env->DeleteLocalRef(err_info);
                            } else {
                                env->ExceptionClear();
                            }
                        } else {
                            env->ExceptionClear();
                        }
                        env->DeleteLocalRef(errs_list);
                    }
                }
                if (comp_cls) env->DeleteLocalRef(comp_cls);
                env->DeleteLocalRef(companion_obj);
            }
            env->DeleteLocalRef(hot_reloader_cls);
        }
    }

    env->DeleteLocalRef(list_cls);
    return formatted;
}

bool query_recomposer_work_state(
    JNIEnv* env,
    jobject class_loader,
    jmethodID load_class_mid,
    jlong* out_total_change_count
) {
    if (out_total_change_count) *out_total_change_count = 0;
    if (!env || !class_loader || !load_class_mid) return false;

    jclass recomposer_cls = load_app_class(env, class_loader, load_class_mid, "androidx.compose.runtime.Recomposer");
    if (!recomposer_cls) return false;

    jmethodID get_running_mid = env->GetStaticMethodID(
        recomposer_cls,
        "access$get_runningRecomposers$cp",
        "()Lkotlinx/coroutines/flow/MutableStateFlow;"
    );
    if (env->ExceptionCheck()) env->ExceptionClear();
    jobject state_flow = get_running_mid ? env->CallStaticObjectMethod(recomposer_cls, get_running_mid) : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        state_flow = nullptr;
    }

    bool any_pending = false;
    jlong total_changes = 0;

    if (state_flow) {
        jclass sf_cls = env->GetObjectClass(state_flow);
        jmethodID get_val_mid = sf_cls ? env->GetMethodID(sf_cls, "getValue", "()Ljava/lang/Object;") : nullptr;
        if (env->ExceptionCheck()) env->ExceptionClear();
        jobject recomposer_set = get_val_mid ? env->CallObjectMethod(state_flow, get_val_mid) : nullptr;
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            recomposer_set = nullptr;
        }
        if (recomposer_set) {
            jclass iterable_cls = env->FindClass("java/lang/Iterable");
            jclass iterator_cls = env->FindClass("java/util/Iterator");
            jmethodID iterator_mid = iterable_cls ? env->GetMethodID(iterable_cls, "iterator", "()Ljava/util/Iterator;") : nullptr;
            jmethodID has_next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "hasNext", "()Z") : nullptr;
            jmethodID next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "next", "()Ljava/lang/Object;") : nullptr;

            jobject iter = iterator_mid ? env->CallObjectMethod(recomposer_set, iterator_mid) : nullptr;
            while (iter && has_next_mid && env->CallBooleanMethod(iter, has_next_mid)) {
                jobject info_obj = env->CallObjectMethod(iter, next_mid);
                if (!info_obj) continue;
                jclass info_cls = env->GetObjectClass(info_obj);
                if (info_cls) {
                    jmethodID pending_mid = env->GetMethodID(info_cls, "getHasPendingWork", "()Z");
                    if (env->ExceptionCheck()) env->ExceptionClear();
                    if (pending_mid) {
                        jboolean pending = env->CallBooleanMethod(info_obj, pending_mid);
                        if (!env->ExceptionCheck() && pending) {
                            any_pending = true;
                        } else if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                        }
                    }
                    jmethodID changes_mid = env->GetMethodID(info_cls, "getChangeCount", "()J");
                    if (env->ExceptionCheck()) env->ExceptionClear();
                    if (changes_mid) {
                        jlong count = env->CallLongMethod(info_obj, changes_mid);
                        if (!env->ExceptionCheck()) {
                            total_changes += count;
                        } else {
                            env->ExceptionClear();
                        }
                    }
                    env->DeleteLocalRef(info_cls);
                }
                env->DeleteLocalRef(info_obj);
            }
            if (iter) env->DeleteLocalRef(iter);
            if (iterable_cls) env->DeleteLocalRef(iterable_cls);
            if (iterator_cls) env->DeleteLocalRef(iterator_cls);
            env->DeleteLocalRef(recomposer_set);
        }
        if (sf_cls) env->DeleteLocalRef(sf_cls);
        env->DeleteLocalRef(state_flow);
    }
    env->DeleteLocalRef(recomposer_cls);

    if (out_total_change_count) *out_total_change_count = total_changes;
    return any_pending;
}

jobject get_recomposer_current_error(JNIEnv* env, jclass info_cls, jobject info_obj) {
    if (!info_cls || !info_obj) return nullptr;
    jmethodID cur_err_mid = env->GetMethodID(
        info_cls, "getCurrentError", "()Landroidx/compose/runtime/RecomposerErrorInformation;"
    );
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!cur_err_mid) {
        cur_err_mid = env->GetMethodID(
            info_cls, "getCurrentError", "()Landroidx/compose/runtime/RecomposerErrorInfo;"
        );
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (!cur_err_mid) return nullptr;
    jobject err_obj = env->CallObjectMethod(info_obj, cur_err_mid);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return err_obj;
}

jobject get_failed_compositions(JNIEnv* env, jclass recomposer_cls, jobject recomposer_obj) {
    if (!recomposer_cls || !recomposer_obj) return nullptr;
    jfieldID failed_fid = env->GetFieldID(recomposer_cls, "failedCompositions", "Ljava/util/List;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    if (!failed_fid) return nullptr;
    jobject list = env->GetObjectField(recomposer_obj, failed_fid);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return list;
}

int query_failed_compositions_size(JNIEnv* env, jclass recomposer_cls, jobject recomposer_obj, jmethodID size_mid) {
    if (!size_mid) return 0;
    jobject failed_list = get_failed_compositions(env, recomposer_cls, recomposer_obj);
    if (!failed_list) return 0;
    jint sz = env->CallIntMethod(failed_list, size_mid);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        sz = 0;
    }
    env->DeleteLocalRef(failed_list);
    return sz > 0 ? static_cast<int>(sz) : 0;
}

bool read_composition_is_root(JNIEnv* env, jobject composition, bool& is_root) {
    jclass cls = env->GetObjectClass(composition);
    jmethodID method = env->GetMethodID(cls, "isRoot", "()Z");
    env->DeleteLocalRef(cls);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!method) return false;
    is_root = env->CallBooleanMethod(composition, method) == JNI_TRUE;
    if (!env->ExceptionCheck()) return true;
    env->ExceptionClear();
    return false;
}

jmethodID optional_method(JNIEnv* env, jclass cls, const char* name, const char* signature) {
    jmethodID method = cls ? env->GetMethodID(cls, name, signature) : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    return method;
}

jobject read_object_field(JNIEnv* env, jobject object, const char* name, const char* signature) {
    if (!object) return nullptr;
    jclass cls = env->GetObjectClass(object);
    jfieldID field = env->GetFieldID(cls, name, signature);
    env->DeleteLocalRef(cls);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!field) return nullptr;
    jobject value = env->GetObjectField(object, field);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }
    return value;
}

jobject composition_composer(JNIEnv* env, jobject composition) {
    jobject composer = read_object_field(env, composition, "composer", "Landroidx/compose/runtime/ComposerImpl;");
    if (!composer) {
        composer = read_object_field(env, composition, "composer", "Landroidx/compose/runtime/InternalComposer;");
    }
    return composer;
}

jfieldID child_composition_count_field(JNIEnv* env, jobject composer) {
    if (!composer) return nullptr;
    jclass cls = env->GetObjectClass(composer);
    jfieldID field = env->GetFieldID(cls, "childrenComposing", "I");
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(cls);
    return field;
}

jmethodID composition_runtime_method(JNIEnv* env, jclass cls, const char* name, const char* signature) {
    std::string qualified = std::string(name) + "$runtime";
    jmethodID method = optional_method(env, cls, qualified.c_str(), signature);
    if (!method) {
        qualified += "_release";
        method = optional_method(env, cls, qualified.c_str(), signature);
    }
    return method ? method : optional_method(env, cls, name, signature);
}

jobject enclosing_composition(JNIEnv* env, jobject context) {
    if (!context) return nullptr;
    jclass cls = env->GetObjectClass(context);
    jmethodID get_composition = composition_runtime_method(
        env, cls, "getComposition", "()Landroidx/compose/runtime/Composition;"
    );
    jobject composition = get_composition ? env->CallObjectMethod(context, get_composition) : nullptr;
    env->DeleteLocalRef(cls);
    if (!env->ExceptionCheck()) return composition;
    env->ExceptionClear();
    return nullptr;
}

bool composition_flag(JNIEnv* env, jobject comp, const char* name) {
    jclass cls = env->GetObjectClass(comp);
    jmethodID getter = optional_method(env, cls, name, "()Z");
    env->DeleteLocalRef(cls);
    bool value = getter && env->CallBooleanMethod(comp, getter) == JNI_TRUE;
    if (!env->ExceptionCheck()) return value;
    env->ExceptionClear();
    return false;
}

jobject known_compositions(JNIEnv* env, jobject recomposer) {
    if (!recomposer) return nullptr;
    jclass cls = env->GetObjectClass(recomposer);
    jmethodID method = optional_method(env, cls, "knownCompositions", "()Ljava/util/List;");
    env->DeleteLocalRef(cls);
    jobject list = method ? env->CallObjectMethod(recomposer, method) : nullptr;
    if (!env->ExceptionCheck()) return list;
    env->ExceptionClear();
    return nullptr;
}

bool is_known_composition(JNIEnv* env, jobject known, jobject composition) {
    if (!known) return false;
    jclass cls = env->GetObjectClass(known);
    jmethodID contains = optional_method(env, cls, "contains", "(Ljava/lang/Object;)Z");
    env->DeleteLocalRef(cls);
    bool found = contains && env->CallBooleanMethod(known, contains, composition) == JNI_TRUE;
    if (!env->ExceptionCheck()) return found;
    env->ExceptionClear();
    return false;
}

struct RecomposerRecoveryWatch {
    jobject info;
    jobject prior_error;
    jobjectArray roots;
    jmethodID get_count;
    jlong initial_count;
    bool require_frame;
};

struct RecomposerRecoveryState {
    std::string name;
    int failed = 0;
    bool pending = false;
    bool has_error = false;
    bool has_prior_error = false;
    bool frame_advanced = false;
    int roots_missing = 0;
    int roots_pending = 0;
    int roots_with_unfinished_children = 0;
};

RecomposerRecoveryState read_recomposer_recovery(JNIEnv* env, const RecomposerRecoveryWatch& watch) {
    RecomposerRecoveryState state;
    if (!watch.info || env->PushLocalFrame(16) != JNI_OK) return state;
    jclass info_cls = env->GetObjectClass(watch.info);
    jmethodID get_state = optional_method(env, info_cls, "getState", "()Lkotlinx/coroutines/flow/Flow;");
    jobject flow = get_state ? env->CallObjectMethod(watch.info, get_state) : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jclass flow_cls = flow ? env->GetObjectClass(flow) : nullptr;
    jmethodID get_value = optional_method(env, flow_cls, "getValue", "()Ljava/lang/Object;");
    jobject value = get_value ? env->CallObjectMethod(flow, get_value) : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jclass enum_cls = value ? env->GetObjectClass(value) : nullptr;
    jmethodID get_name = optional_method(env, enum_cls, "name", "()Ljava/lang/String;");
    jstring name = get_name ? static_cast<jstring>(env->CallObjectMethod(value, get_name)) : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    state.name = jstring_to_std_string(env, name);

    jobject error = get_recomposer_current_error(env, info_cls, watch.info);
    state.has_error = error != nullptr;
    state.has_prior_error = error && env->IsSameObject(error, watch.prior_error);

    jmethodID get_pending = optional_method(env, info_cls, "getHasPendingWork", "()Z");
    jboolean pending = get_pending ? env->CallBooleanMethod(watch.info, get_pending) : JNI_FALSE;
    if (env->ExceptionCheck()) env->ExceptionClear();
    else state.pending = pending == JNI_TRUE;
    if (watch.get_count) {
        jlong count = env->CallLongMethod(watch.info, watch.get_count);
        if (env->ExceptionCheck()) env->ExceptionClear();
        else state.frame_advanced = count > watch.initial_count;
    }

    jobject recomposer = read_object_field(env, watch.info, "this$0", "Landroidx/compose/runtime/Recomposer;");
    jobject lock = read_object_field(env, recomposer, "stateLock", "Ljava/lang/Object;");
    if (lock && env->MonitorEnter(lock) == JNI_OK) {
        jclass recomposer_cls = env->GetObjectClass(recomposer);
        jclass list_cls = env->FindClass("java/util/List");
        state.failed = query_failed_compositions_size(
            env, recomposer_cls, recomposer, optional_method(env, list_cls, "size", "()I")
        );
        env->MonitorExit(lock);
    }
    if (watch.roots) {
        jobject known = known_compositions(env, recomposer);
        const jsize count = env->GetArrayLength(watch.roots);
        for (jsize i = 0; i < count; ++i) {
            jobject root = env->GetObjectArrayElement(watch.roots, i);
            if (!is_known_composition(env, known, root) || composition_flag(env, root, "isDisposed")) {
                ++state.roots_missing;
            } else {
                if (composition_flag(env, root, "getHasInvalidations") ||
                    composition_flag(env, root, "getHasPendingChanges")) {
                    ++state.roots_pending;
                }
                jobject composer = composition_composer(env, root);
                jfieldID children = child_composition_count_field(env, composer);
                if (children && env->GetIntField(composer, children) != 0) ++state.roots_with_unfinished_children;
                env->DeleteLocalRef(composer);
            }
            env->DeleteLocalRef(root);
        }
    }
    env->PopLocalFrame(nullptr);
    return state;
}

void log_recomposer_recovery(const char* phase, const RecomposerRecoveryState& state) {
    LOGI("Compose recovery %s: state=%s error=%d failed=%d pending=%d frame_advanced=%d "
         "roots_missing=%d roots_pending=%d roots_with_unfinished_children=%d",
         phase, state.name.empty() ? "unknown" : state.name.c_str(),
         state.has_error, state.failed, state.pending, state.frame_advanced,
         state.roots_missing, state.roots_pending, state.roots_with_unfinished_children);
}

std::string await_compose_recomposition_error(
    JNIEnv* env,
    jobject class_loader,
    jmethodID load_class_mid,
    const std::vector<std::string>& redefined_prefixes,
    jlong initial_change_count,
    const std::vector<RecomposerRecoveryWatch>& recovery_watches,
    bool* out_recovery_confirmed
) {
    const bool recovering = !recovery_watches.empty();
    *out_recovery_confirmed = !recovering;
    bool ready_last_tick = false;
    bool saw_pending = false;
    bool saw_change = false;
    int max_attempts = recovering ? 40 : 16;
    for (int attempt = 0; attempt < max_attempts; attempt++) {
        usleep(15000); // Allow Choreographer to run outside Agent_OnAttach.
        bool ready = true;
        bool stale_error = false;
        if (recovering) {
            for (const auto& watch : recovery_watches) {
                auto state = read_recomposer_recovery(env, watch);
                stale_error |= state.has_prior_error;
                // Synchronous setContent need not increment changeCount. If work remains
                // queued after it, require evidence that ordinary frames are being processed.
                bool active = state.name == "Idle" || state.name == "PendingWork";
                ready &= active && !state.has_error && state.failed == 0 &&
                         state.roots_missing == 0 && state.roots_pending == 0 &&
                         state.roots_with_unfinished_children == 0 &&
                         (state.frame_advanced || (!watch.require_frame && !state.pending));
            }
        }

        if (!stale_error) {
            std::string error = extract_compose_recomposer_error(env, class_loader, load_class_mid, redefined_prefixes);
            if (!error.empty()) return error;
        }

        if (!recovering) {
            jlong count = 0;
            bool pending = query_recomposer_work_state(env, class_loader, load_class_mid, &count);
            saw_pending |= pending;
            bool advanced = count > initial_change_count;
            if (!pending && (advanced ? saw_change : saw_pending || attempt >= 5)) {
                return extract_compose_recomposer_error(env, class_loader, load_class_mid, redefined_prefixes);
            }
            saw_change |= advanced;
            continue;
        }

        // Give SubcomposeLayout another frame to run measurement after recovery.
        if ((ready && ready_last_tick) || attempt == max_attempts - 1) {
            *out_recovery_confirmed = ready;
            for (const auto& watch : recovery_watches) {
                log_recomposer_recovery(ready ? "confirmed" : "timed out", read_recomposer_recovery(env, watch));
            }
            break;
        }
        ready_last_tick = ready;
    }
    return recovering
        ? ""
        : extract_compose_recomposer_error(env, class_loader, load_class_mid, redefined_prefixes);
}

jobject find_composition_root(JNIEnv* env, jobject composition) {
    jobject current = env->NewLocalRef(composition);
    while (current) {
        bool is_root = false;
        if (read_composition_is_root(env, current, is_root) && is_root) return current;

        jobject parent = read_object_field(env, current, "parent", "Landroidx/compose/runtime/CompositionContext;");
        jobject enclosing = enclosing_composition(env, parent);
        env->DeleteLocalRef(parent);
        bool is_same = enclosing && env->IsSameObject(current, enclosing);
        env->DeleteLocalRef(current);
        if (is_same) {
            env->DeleteLocalRef(enclosing);
            return nullptr;
        }
        current = enclosing;
    }
    return nullptr;
}

bool contains_composition(JNIEnv* env, const std::vector<jobject>& compositions, jobject candidate) {
    if (!candidate) return false;
    for (jobject composition : compositions) {
        if (env->IsSameObject(composition, candidate)) return true;
    }
    return false;
}

void repair_aborted_child_compositions(
    JNIEnv* env, const std::vector<jobject>& candidates, std::vector<jobject>& roots
) {
    // Recovery runs on the UI thread. A positive count is stale once composition has stopped.
    for (jobject comp : candidates) {
        if (composition_flag(env, comp, "isComposing")) return;
    }
    for (jobject child : candidates) {
        if (env->PushLocalFrame(12) != JNI_OK) return;
        jobject context = read_object_field(env, child, "parent", "Landroidx/compose/runtime/CompositionContext;");
        jobject parent = enclosing_composition(env, context);
        jobject composer = composition_composer(env, parent);
        jfieldID children = child_composition_count_field(env, composer);
        const jint initial = children ? env->GetIntField(composer, children) : 0;
        jint remaining = initial;
        if (remaining > 0 && !composition_flag(env, parent, "isComposing")) {
            jclass context_cls = env->GetObjectClass(context);
            jmethodID finish = composition_runtime_method(env, context_cls, "doneComposing", "()V");
            // Older Compose aborts a child without calling doneComposing on its parent. While
            // this imbalance persists the parent ignores state reads, even during setContent.
            while (finish && remaining > 0) {
                env->CallVoidMethod(context, finish);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    break;
                }
                jint next = env->GetIntField(composer, children);
                if (next != remaining - 1) break;
                remaining = next;
            }
        }
        jobject root = nullptr;
        if (remaining < initial) {
            LOGI("Balanced %d aborted child composition(s) before rebuilding Compose content", initial - remaining);
            root = find_composition_root(env, parent);
            if (contains_composition(env, roots, root)) root = nullptr;
        }
        root = env->PopLocalFrame(root);
        if (root) roots.push_back(root);
    }
}

constexpr const char* RECOMPOSER_ERROR_STATE = "()Landroidx/compose/runtime/Recomposer$RecomposerErrorState;";

void resume_recomposer_work(
    JNIEnv* env, jobject class_loader, jmethodID load_class_mid, jobject continuation
) {
    jclass cls = env->GetObjectClass(continuation);
    jmethodID try_resume = optional_method(
        env, cls, "tryResume", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
    );
    jmethodID complete_resume = optional_method(env, cls, "completeResume", "(Ljava/lang/Object;)V");
    if (!try_resume || !complete_resume) return;
    jclass unit_cls = load_app_class(env, class_loader, load_class_mid, "kotlin.Unit");
    jfieldID instance = unit_cls ? env->GetStaticFieldID(unit_cls, "INSTANCE", "Lkotlin/Unit;") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    jobject unit = instance ? env->GetStaticObjectField(unit_cls, instance) : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!unit) return;

    // Newer Compose already resumes the continuation. Claim it atomically if still suspended.
    jobject token = env->CallObjectMethod(continuation, try_resume, unit, nullptr);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    } else if (token) {
        env->CallVoidMethod(continuation, complete_resume, token);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        } else {
            LOGI("Resumed suspended Compose work after clearing a runtime error");
        }
    }
}

bool clear_recomposer_error_state(
    JNIEnv* env, jobject class_loader, jmethodID load_class_mid,
    jobject recomposer, jobject info, jmethodID reset
) {
    if (!info || !reset || env->PushLocalFrame(12) != JNI_OK) return false;
    jobject lock = read_object_field(env, recomposer, "stateLock", "Ljava/lang/Object;");
    constexpr const char* continuation_type = "Lkotlinx/coroutines/CancellableContinuation;";
    jobject before = nullptr;
    if (lock && env->MonitorEnter(lock) == JNI_OK) {
        before = read_object_field(env, recomposer, "workContinuation", continuation_type);
        env->MonitorExit(lock);
    }
    jobject previous = env->CallObjectMethod(info, reset);
    bool reset_succeeded = !env->ExceptionCheck();
    if (!reset_succeeded) env->ExceptionClear();

    // Older Compose loses the continuation returned by deriveStateLocked() when resetErrorState()
    // finds work queued during the error. Preserve the runner and let it process that work.
    if (reset_succeeded && previous && before && env->MonitorEnter(lock) == JNI_OK) {
        jobject after = read_object_field(env, recomposer, "workContinuation", continuation_type);
        env->MonitorExit(lock);
        if (!env->IsSameObject(before, after)) {
            resume_recomposer_work(env, class_loader, load_class_mid, before);
        }
    }
    env->PopLocalFrame(nullptr);
    return reset_succeeded;
}

struct RootRecovery {
    int reset_count = 0;
    int recomposed_count = 0;
    jobjectArray rebuilt_roots = nullptr;
};

RootRecovery rebuild_failed_roots(
    JNIEnv* env, jobject class_loader, jmethodID load_class_mid,
    jclass recomposer_cls, jobject recomposer, jclass info_cls, jobject info,
    jclass list_cls, jmethodID size_mid, jmethodID get_mid
) {
    RootRecovery result;
    if (!recomposer || !size_mid || !get_mid || env->PushLocalFrame(32) != JNI_OK) {
        return result;
    }

    // Use Compose's save/dispose and recompose primitives on the affected roots only.
    jclass holder_cls = load_app_class(
        env, class_loader, load_class_mid, "androidx.compose.runtime.Recomposer$HotReloadable"
    );
    jmethodID ctor = optional_method(env, holder_cls, "<init>", "(Landroidx/compose/runtime/CompositionImpl;)V");
    jmethodID clear = optional_method(env, holder_cls, "clearContent", "()V");
    jmethodID restore = optional_method(env, holder_cls, "resetContent", "()V");
    jmethodID recompose = optional_method(env, holder_cls, "recompose", "()V");
    jmethodID reset_error = optional_method(env, info_cls, "resetErrorState", RECOMPOSER_ERROR_STATE);
    jmethodID to_array = optional_method(env, list_cls, "toArray", "()[Ljava/lang/Object;");
    jmethodID remove = optional_method(env, list_cls, "remove", "(Ljava/lang/Object;)Z");
    jobject lock = read_object_field(env, recomposer, "stateLock", "Ljava/lang/Object;");
    if (!ctor || !clear || !restore || !recompose || !reset_error || !to_array || !remove || !lock) {
        env->PopLocalFrame(nullptr);
        return result;
    }

    jobject prior_error = get_recomposer_current_error(env, info_cls, info);
    jobjectArray failed = nullptr;
    bool concurrent_work = false;
    if (env->MonitorEnter(lock) == JNI_OK) {
        jfieldID outstanding = env->GetFieldID(recomposer_cls, "concurrentCompositionsOutstanding", "I");
        if (env->ExceptionCheck()) env->ExceptionClear();
        concurrent_work = outstanding && env->GetIntField(recomposer, outstanding) > 0;
        jobject failed_list = get_failed_compositions(env, recomposer_cls, recomposer);
        if (failed_list) {
            failed = static_cast<jobjectArray>(env->CallObjectMethod(failed_list, to_array));
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->MonitorExit(lock);
    }

    std::vector<jobject> roots;
    std::vector<jobject> candidates;
    std::vector<std::pair<jobject, jobject>> failed_with_roots;
    jsize failed_count = failed ? env->GetArrayLength(failed) : 0;
    for (jsize i = 0; i < failed_count; i++) {
        jobject comp = env->GetObjectArrayElement(failed, i);
        if (!comp) continue;
        candidates.push_back(comp);
        jobject root = find_composition_root(env, comp);
        if (root && !contains_composition(env, roots, root)) roots.push_back(root);
        failed_with_roots.emplace_back(comp, root);
    }

    // A recomposition can fail before Compose records its child in failedCompositions.
    jobject known = known_compositions(env, recomposer);
    jint known_count = known ? env->CallIntMethod(known, size_mid) : 0;
    std::vector<jobject> known_roots;
    for (jint i = 0; i < known_count && !env->ExceptionCheck(); i++) {
        jobject comp = env->CallObjectMethod(known, get_mid, i);
        if (!comp) continue;
        bool is_root = false;
        if (read_composition_is_root(env, comp, is_root) && is_root) known_roots.push_back(comp);
        candidates.push_back(comp);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!concurrent_work) repair_aborted_child_compositions(env, candidates, roots);

    // A runtime may report an error without identifying a failed composition. Rebuild only
    // when the recomposer has a single known root in that case.
    if (roots.empty() && known_roots.size() == 1) roots.swap(known_roots);

    std::vector<jobject> cleared_roots;
    std::vector<jobject> holders;
    for (jobject root : roots) {
        jobject holder = env->NewObject(holder_cls, ctor, root);
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (!holder) continue;
        env->CallVoidMethod(holder, clear);
        bool cleared = !env->ExceptionCheck();
        if (!cleared) env->ExceptionClear();
        env->CallVoidMethod(holder, restore);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            continue;
        }
        if (cleared) {
            result.reset_count++;
            cleared_roots.push_back(root);
            holders.push_back(holder);
        }
    }

    jobject current_error = get_recomposer_current_error(env, info_cls, info);
    bool new_error = current_error && !env->IsSameObject(prior_error, current_error);
    if (!holders.empty() && !new_error &&
        clear_recomposer_error_state(env, class_loader, load_class_mid, recomposer, info, reset_error)) {
        // Roots cleared above will run below. Their old failed children must be recreated
        // through the new tree instead of being retried against an obsolete parent scope.
        if (failed_count > 0 && env->MonitorEnter(lock) == JNI_OK) {
            jobject failed_list = get_failed_compositions(env, recomposer_cls, recomposer);
            for (const auto& entry : failed_with_roots) {
                if (!failed_list || env->ExceptionCheck()) break;
                if (contains_composition(env, cleared_roots, entry.second)) {
                    env->CallBooleanMethod(failed_list, remove, entry.first);
                }
            }
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->MonitorExit(lock);
        }
        for (size_t i = 0; i < holders.size(); ++i) {
            jobject root = cleared_roots[i];
            env->CallVoidMethod(holders[i], recompose);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                break;
            }
            jobject error = get_recomposer_current_error(env, info_cls, info);
            if (error) break;
            jobject registered = known_compositions(env, recomposer);
            if (!is_known_composition(env, registered, root) && !composition_flag(env, root, "isDisposed")) {
                // setContent goes through Compose's normal registration and observation path.
                env->CallVoidMethod(holders[i], recompose);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    break;
                }
                if (get_recomposer_current_error(env, info_cls, info)) break;
            }
            result.recomposed_count++;

            // Queue a composition-specific probe. The recovery worker checks this root's
            // invalidations, so frames produced by a lazy item cannot hide a stuck root.
            jclass root_cls = env->GetObjectClass(root);
            jmethodID invalidate = optional_method(env, root_cls, "invalidateAll", "()V");
            if (invalidate) env->CallVoidMethod(root, invalidate);
            if (env->ExceptionCheck()) env->ExceptionClear();
            env->DeleteLocalRef(root_cls);
        }
    }
    jobjectArray rebuilt = nullptr;
    if (result.recomposed_count > 0) {
        jclass object_cls = env->FindClass("java/lang/Object");
        rebuilt = env->NewObjectArray(result.recomposed_count, object_cls, nullptr);
        if (env->ExceptionCheck()) env->ExceptionClear();
        for (jsize i = 0; rebuilt && i < result.recomposed_count; ++i) {
            env->SetObjectArrayElement(rebuilt, i, cleared_roots[i]);
        }
    }
    result.rebuilt_roots = static_cast<jobjectArray>(env->PopLocalFrame(rebuilt));
    return result;
}

void invalidate_single_composition(
    JNIEnv* env,
    jobject comp,
    jclass comp_cls,
    bool* out_triggered
) {
    jfieldID composer_fid = env->GetFieldID(comp_cls, "composer", "Landroidx/compose/runtime/ComposerImpl;");
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (!composer_fid) {
        composer_fid = env->GetFieldID(comp_cls, "composer", "Landroidx/compose/runtime/InternalComposer;");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (composer_fid) {
        jobject composer_obj = env->GetObjectField(comp, composer_fid);
        if (composer_obj) {
            jclass composer_cls = env->GetObjectClass(composer_obj);
            jmethodID force_mid = env->GetMethodID(composer_cls, "forceRecomposeScopes$runtime", "()Z");
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (!force_mid) {
                force_mid = env->GetMethodID(composer_cls, "forceRecomposeScopes$runtime_release", "()Z");
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            if (!force_mid) {
                force_mid = env->GetMethodID(composer_cls, "forceRecomposeScopes", "()Z");
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            if (force_mid) {
                env->CallBooleanMethod(composer_obj, force_mid);
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            env->DeleteLocalRef(composer_cls);
            env->DeleteLocalRef(composer_obj);
        }
    }
    jmethodID inv_all_mid = env->GetMethodID(comp_cls, "invalidateAll", "()V");
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (inv_all_mid) {
        env->CallVoidMethod(comp, inv_all_mid);
        if (!env->ExceptionCheck()) {
            if (out_triggered) *out_triggered = true;
            LOGI("Called CompositionImpl.invalidateAll()");
        } else {
            env->ExceptionClear();
        }
    }
    jfieldID parent_fid = env->GetFieldID(comp_cls, "parent", "Landroidx/compose/runtime/CompositionContext;");
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (parent_fid) {
        jobject parent_obj = env->GetObjectField(comp, parent_fid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            parent_obj = nullptr;
        }
        if (parent_obj) {
            jclass parent_cls = env->GetObjectClass(parent_obj);
            jmethodID parent_inv_mid = parent_cls
                ? env->GetMethodID(
                    parent_cls,
                    "invalidate$runtime",
                    "(Landroidx/compose/runtime/ControlledComposition;)V"
                )
                : nullptr;
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (!parent_inv_mid && parent_cls) {
                parent_inv_mid = env->GetMethodID(
                    parent_cls,
                    "invalidate$runtime_release",
                    "(Landroidx/compose/runtime/ControlledComposition;)V"
                );
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
            if (parent_inv_mid) {
                env->CallVoidMethod(parent_obj, parent_inv_mid, comp);
                if (!env->ExceptionCheck()) {
                    if (out_triggered) *out_triggered = true;
                } else {
                    env->ExceptionClear();
                }
            }
            if (parent_cls) env->DeleteLocalRef(parent_cls);
            env->DeleteLocalRef(parent_obj);
        }
    }
}

bool trigger_compose_hot_reload(
    JNIEnv* env,
    jobject class_loader,
    jmethodID load_class_mid,
    const std::vector<std::string>& redefined_prefixes,
    const std::vector<jint>& reset_scope_keys,
    const std::vector<std::string>& reset_scope_classes,
    const std::vector<jint>& changed_scope_keys,
    const std::vector<std::string>& invalidate_all_scope_classes,
    bool* out_matched_any_scope,
    jlong* out_initial_change_count,
    int* out_recomposed_count,
    int* out_state_reset_count,
    std::vector<RecomposerRecoveryWatch>& recovery_watches
) {
    bool triggered = false;
    int recomposed_count = 0;
    int state_reset_count = 0;
    bool had_prior_compose_error = false;
    if (out_matched_any_scope) *out_matched_any_scope = false;
    if (out_recomposed_count) *out_recomposed_count = 0;
    if (out_state_reset_count) *out_state_reset_count = 0;

    jlong initial_change_count = 0;
    query_recomposer_work_state(env, class_loader, load_class_mid, &initial_change_count);
    if (out_initial_change_count) *out_initial_change_count = initial_change_count;

    jclass hot_reloader_kt = load_app_class(env, class_loader, load_class_mid, "androidx.compose.runtime.HotReloaderKt");

    // Enable Recomposer hot-reload error-capture mode once without triggering a spurious
    // double invalidation pass on unrelated compositions (such as OutlinedTextField / CoreTextField).
    static bool s_hot_reload_mode_enabled = false;
    if (!s_hot_reload_mode_enabled) {
        jclass rec_cls_init = load_app_class(env, class_loader, load_class_mid, "androidx.compose.runtime.Recomposer");
        bool enabled_via_companion = false;
        if (rec_cls_init) {
            jfieldID comp_fid = env->GetStaticFieldID(
                rec_cls_init, "Companion", "Landroidx/compose/runtime/Recomposer$Companion;"
            );
            if (env->ExceptionCheck()) env->ExceptionClear();
            jobject comp_obj = comp_fid ? env->GetStaticObjectField(rec_cls_init, comp_fid) : nullptr;
            if (env->ExceptionCheck()) { env->ExceptionClear(); comp_obj = nullptr; }
            if (comp_obj) {
                jclass c_cls = env->GetObjectClass(comp_obj);
                jmethodID set_hr_mid = c_cls
                    ? env->GetMethodID(c_cls, "setHotReloadEnabled$runtime", "(Z)V")
                    : nullptr;
                if (env->ExceptionCheck()) env->ExceptionClear();
                if (!set_hr_mid && c_cls) {
                    set_hr_mid = env->GetMethodID(c_cls, "setHotReloadEnabled$runtime_release", "(Z)V");
                    if (env->ExceptionCheck()) env->ExceptionClear();
                }
                if (!set_hr_mid && c_cls) {
                    set_hr_mid = env->GetMethodID(c_cls, "setHotReloadEnabled", "(Z)V");
                    if (env->ExceptionCheck()) env->ExceptionClear();
                }
                if (set_hr_mid) {
                    env->CallVoidMethod(comp_obj, set_hr_mid, JNI_TRUE);
                    if (!env->ExceptionCheck()) {
                        enabled_via_companion = true;
                        s_hot_reload_mode_enabled = true;
                        LOGI("Enabled Recomposer hot-reload mode via Companion.setHotReloadEnabled(true)");
                    } else {
                        env->ExceptionClear();
                    }
                }
                if (c_cls) env->DeleteLocalRef(c_cls);
                env->DeleteLocalRef(comp_obj);
            }
            env->DeleteLocalRef(rec_cls_init);
        }
        if (!enabled_via_companion && hot_reloader_kt) {
            jmethodID inv_key_mid = env->GetStaticMethodID(hot_reloader_kt, "invalidateGroupsWithKey", "(I)V");
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (inv_key_mid) {
                env->CallStaticVoidMethod(hot_reloader_kt, inv_key_mid, static_cast<jint>(-3));
                if (!env->ExceptionCheck()) {
                    s_hot_reload_mode_enabled = true;
                } else {
                    env->ExceptionClear();
                }
            }
        }
    }

    jobject empty_slot_obj = nullptr;
    jclass composer_itf = load_app_class(env, class_loader, load_class_mid, "androidx.compose.runtime.Composer");
    if (composer_itf) {
        jfieldID comp_companion_fid = env->GetStaticFieldID(
            composer_itf,
            "Companion",
            "Landroidx/compose/runtime/Composer$Companion;"
        );
        if (env->ExceptionCheck()) env->ExceptionClear();
        jobject comp_companion = comp_companion_fid
            ? env->GetStaticObjectField(composer_itf, comp_companion_fid)
            : nullptr;
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            comp_companion = nullptr;
        }
        if (comp_companion) {
            jclass cc_cls = env->GetObjectClass(comp_companion);
            jmethodID get_empty_mid = cc_cls ? env->GetMethodID(cc_cls, "getEmpty", "()Ljava/lang/Object;") : nullptr;
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (get_empty_mid) {
                empty_slot_obj = env->CallObjectMethod(comp_companion, get_empty_mid);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    empty_slot_obj = nullptr;
                }
            }
            if (cc_cls) env->DeleteLocalRef(cc_cls);
            env->DeleteLocalRef(comp_companion);
        }
        env->DeleteLocalRef(composer_itf);
    }

    jclass composable_lambda_cls = load_app_class(
        env,
        class_loader,
        load_class_mid,
        "androidx.compose.runtime.internal.ComposableLambdaImpl"
    );
    jfieldID block_fid = composable_lambda_cls
        ? env->GetFieldID(composable_lambda_cls, "_block", "Ljava/lang/Object;")
        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jclass kotlin_func_cls = load_app_class(env, class_loader, load_class_mid, "kotlin.Function");
    if (env->ExceptionCheck()) env->ExceptionClear();

    jclass class_cls = env->FindClass("java/lang/Class");
    jmethodID get_name_mid = class_cls ? env->GetMethodID(class_cls, "getName", "()Ljava/lang/String;") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jclass recomposer_cls = load_app_class(env, class_loader, load_class_mid, "androidx.compose.runtime.Recomposer");
    if (recomposer_cls) {
        jmethodID get_running_mid = env->GetStaticMethodID(
            recomposer_cls,
            "access$get_runningRecomposers$cp",
            "()Lkotlinx/coroutines/flow/MutableStateFlow;"
        );
        if (env->ExceptionCheck()) env->ExceptionClear();
        jmethodID known_comps_mid = env->GetStaticMethodID(
            recomposer_cls,
            "access$knownCompositions",
            "(Landroidx/compose/runtime/Recomposer;)Ljava/util/List;"
        );
        if (env->ExceptionCheck()) env->ExceptionClear();

        jobject state_flow = get_running_mid ? env->CallStaticObjectMethod(recomposer_cls, get_running_mid) : nullptr;
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            state_flow = nullptr;
        }
        if (state_flow) {
            jclass sf_cls = env->GetObjectClass(state_flow);
            jmethodID get_val_mid = sf_cls ? env->GetMethodID(sf_cls, "getValue", "()Ljava/lang/Object;") : nullptr;
            if (env->ExceptionCheck()) env->ExceptionClear();
            jobject recomposer_set = get_val_mid ? env->CallObjectMethod(state_flow, get_val_mid) : nullptr;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                recomposer_set = nullptr;
            }
            if (recomposer_set && known_comps_mid) {
                jclass iterable_cls = env->FindClass("java/lang/Iterable");
                jclass iterator_cls = env->FindClass("java/util/Iterator");
                jclass list_cls = env->FindClass("java/util/List");
                jmethodID iterator_mid = iterable_cls ? env->GetMethodID(iterable_cls, "iterator", "()Ljava/util/Iterator;") : nullptr;
                jmethodID has_next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "hasNext", "()Z") : nullptr;
                jmethodID next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "next", "()Ljava/lang/Object;") : nullptr;
                jmethodID size_mid = list_cls ? env->GetMethodID(list_cls, "size", "()I") : nullptr;
                jmethodID get_mid = list_cls ? env->GetMethodID(list_cls, "get", "(I)Ljava/lang/Object;") : nullptr;

                jobject iter = iterator_mid ? env->CallObjectMethod(recomposer_set, iterator_mid) : nullptr;
                while (iter && has_next_mid && env->CallBooleanMethod(iter, has_next_mid)) {
                    jobject info_obj = env->CallObjectMethod(iter, next_mid);
                    if (!info_obj) continue;
                    jclass info_cls = env->GetObjectClass(info_obj);
                    jfieldID this0_fid = info_cls ? env->GetFieldID(info_cls, "this$0", "Landroidx/compose/runtime/Recomposer;") : nullptr;
                    if (env->ExceptionCheck()) env->ExceptionClear();
                    jobject recomposer_obj = this0_fid ? env->GetObjectField(info_obj, this0_fid) : nullptr;

                    // 1. Inspect prior Compose error before modifying Recomposer state.
                    jobject prior_err_obj = get_recomposer_current_error(env, info_cls, info_obj);
                    bool this_recomposer_had_error = (prior_err_obj != nullptr);
                    if (this_recomposer_had_error) {
                        had_prior_compose_error = true;
                    }
                    int retried_count = 0;
                    RootRecovery recovery;
                    if (this_recomposer_had_error) {
                        recovery = rebuild_failed_roots(
                            env, class_loader, load_class_mid, recomposer_cls, recomposer_obj, info_cls,
                            info_obj, list_cls, size_mid, get_mid
                        );
                        if (recovery.reset_count > 0) {
                            state_reset_count += recovery.reset_count;
                            triggered = true;
                            LOGI("Reset %d failed Compose root(s), recomposed %d",
                                 recovery.reset_count, recovery.recomposed_count);
                        }
                    }
                    jobject after_rebuild = get_recomposer_current_error(env, info_cls, info_obj);
                    bool retry_produced_new_error = after_rebuild && !env->IsSameObject(prior_err_obj, after_rebuild);
                    env->DeleteLocalRef(after_rebuild);
                    jmethodID retry_mid = optional_method(env, info_cls, "retryFailedCompositions", "()V");
                    int failed_before = query_failed_compositions_size(env, recomposer_cls, recomposer_obj, size_mid);

                    if (!retry_produced_new_error && retry_mid && failed_before > 0) {
                        env->CallVoidMethod(info_obj, retry_mid);
                        if (env->ExceptionCheck()) env->ExceptionClear();
                        if (failed_before > 0) {
                            int failed_after = query_failed_compositions_size(
                                env, recomposer_cls, recomposer_obj, size_mid
                            );
                            if (failed_before > failed_after) {
                                retried_count += (failed_before - failed_after);
                                triggered = true;
                            }
                        }
                        jobject post_retry_err = get_recomposer_current_error(env, info_cls, info_obj);
                        if (post_retry_err != nullptr) {
                            if (!prior_err_obj || !env->IsSameObject(prior_err_obj, post_retry_err)) {
                                retry_produced_new_error = true;
                            }
                            env->DeleteLocalRef(post_retry_err);
                        }
                    }

                    // Clear stale errorState ONLY after retry has run and reported no new error.
                    jmethodID reset_mid = this_recomposer_had_error
                        ? optional_method(env, info_cls, "resetErrorState", RECOMPOSER_ERROR_STATE)
                        : nullptr;
                    if (recovery.recomposed_count == 0 && !retry_produced_new_error &&
                        clear_recomposer_error_state(
                            env, class_loader, load_class_mid, recomposer_obj, info_obj, reset_mid
                        )) {
                        if (retry_mid && recomposer_obj) {
                            int remaining = query_failed_compositions_size(
                                env, recomposer_cls, recomposer_obj, size_mid
                            );
                            if (remaining > 0) {
                                env->CallVoidMethod(info_obj, retry_mid);
                                if (env->ExceptionCheck()) env->ExceptionClear();
                                int after_second = query_failed_compositions_size(
                                    env, recomposer_cls, recomposer_obj, size_mid
                                );
                                if (remaining > after_second) {
                                    retried_count += (remaining - after_second);
                                    triggered = true;
                                }
                                jobject second_err = get_recomposer_current_error(env, info_cls, info_obj);
                                if (second_err != nullptr) {
                                    retry_produced_new_error = true;
                                    env->DeleteLocalRef(second_err);
                                }
                            }
                        }
                    }
                    // Subcompositions can still need invalidation after a synchronous root rebuild.
                    int invalidated_for_recomposer = 0;
                    if (recomposer_obj && !retry_produced_new_error) {
                        jobject comps_list = env->CallStaticObjectMethod(recomposer_cls, known_comps_mid, recomposer_obj);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            comps_list = nullptr;
                        }
                        if (comps_list && size_mid && get_mid) {
                            jint count = env->CallIntMethod(comps_list, size_mid);
                            std::vector<jobject> matched_compositions;

                            // Schedule group recreation before forcing recomposition of the edited scopes.
                            for (jint i = 0; i < count; i++) {
                                jobject comp = env->CallObjectMethod(comps_list, get_mid, i);
                                if (!comp) continue;
                                jclass comp_cls = env->GetObjectClass(comp);
                                CompositionRefresh refresh = refresh_composition_slots(
                                    env,
                                    class_loader,
                                    load_class_mid,
                                    comp,
                                    comp_cls,
                                    empty_slot_obj,
                                    class_cls,
                                    get_name_mid,
                                    composable_lambda_cls,
                                    block_fid,
                                    kotlin_func_cls,
                                    redefined_prefixes,
                                    reset_scope_keys,
                                    reset_scope_classes,
                                    changed_scope_keys,
                                    invalidate_all_scope_classes
                                );
                                if (refresh.cleared_lambdas > 0) {
                                    LOGI("Cleared %d stale cached lambda slot(s) in CompositionImpl", refresh.cleared_lambdas);
                                }
                                state_reset_count += refresh.reset_groups;
                                if (refresh.matched) {
                                    matched_compositions.push_back(comp);
                                    if (out_matched_any_scope) *out_matched_any_scope = true;
                                } else {
                                    env->DeleteLocalRef(comp);
                                }
                                env->DeleteLocalRef(comp_cls);
                            }

                            // Helper edits and error recovery may require a redraw without matching an active scope.
                            bool has_targeted_scopes = !changed_scope_keys.empty() || !reset_scope_keys.empty();
                            bool fallback_after_error = this_recomposer_had_error && retried_count == 0;
                            if (matched_compositions.empty() && (!has_targeted_scopes || fallback_after_error)) {
                                for (jint i = 0; i < count; i++) {
                                    jobject comp = env->CallObjectMethod(comps_list, get_mid, i);
                                    if (comp) matched_compositions.push_back(comp);
                                }
                            }
                            for (jobject comp : matched_compositions) {
                                jclass comp_cls = env->GetObjectClass(comp);
                                bool single_triggered = false;
                                invalidate_single_composition(env, comp, comp_cls, &single_triggered);
                                if (single_triggered) {
                                    triggered = true;
                                    invalidated_for_recomposer++;
                                }
                                env->DeleteLocalRef(comp_cls);
                                env->DeleteLocalRef(comp);
                            }
                        }
                        if (comps_list) env->DeleteLocalRef(comps_list);
                    }

                    // Scheduling an invalidation does not undo a synchronous recovery. In the
                    // asynchronous case, only the affected recomposer can confirm its own progress.
                    int completed_synchronously = recovery.recomposed_count + retried_count;
                    recomposed_count += std::max(invalidated_for_recomposer, completed_synchronously);
                    if (this_recomposer_had_error && !retry_produced_new_error) {
                        jmethodID get_count = optional_method(env, info_cls, "getChangeCount", "()J");
                        jlong initial_count = get_count ? env->CallLongMethod(info_obj, get_count) : 0;
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            get_count = nullptr;
                        }
                        jobject global_info = env->NewGlobalRef(info_obj);
                        if (env->ExceptionCheck()) env->ExceptionClear();
                        jobject global_error = env->NewGlobalRef(prior_err_obj);
                        if (env->ExceptionCheck()) env->ExceptionClear();
                        auto global_roots = static_cast<jobjectArray>(env->NewGlobalRef(recovery.rebuilt_roots));
                        if (env->ExceptionCheck()) env->ExceptionClear();
                        recovery_watches.push_back({
                            global_info, global_error, global_roots, get_count, initial_count, completed_synchronously == 0
                        });
                        log_recomposer_recovery("scheduled", read_recomposer_recovery(env, recovery_watches.back()));
                    }

                    env->DeleteLocalRef(recovery.rebuilt_roots);
                    env->DeleteLocalRef(prior_err_obj);
                    if (info_cls) env->DeleteLocalRef(info_cls);
                    if (recomposer_obj) env->DeleteLocalRef(recomposer_obj);
                    env->DeleteLocalRef(info_obj);
                }
                if (iter) env->DeleteLocalRef(iter);
                if (iterable_cls) env->DeleteLocalRef(iterable_cls);
                if (iterator_cls) env->DeleteLocalRef(iterator_cls);
                if (list_cls) env->DeleteLocalRef(list_cls);
                env->DeleteLocalRef(recomposer_set);
            }
            if (sf_cls) env->DeleteLocalRef(sf_cls);
            env->DeleteLocalRef(state_flow);
        }
        env->DeleteLocalRef(recomposer_cls);
    }

    // Only fall back to HotReloaderKt.invalidateGroupsWithKey(-3) if direct CompositionImpl
    // invalidation above could not run (avoids double-invalidating / corrupting CoreTextField scopes
    // during retryFailedCompositions() on Compose 1.10+).
    if (!triggered && !had_prior_compose_error && hot_reloader_kt) {
        jmethodID inv_key_mid = env->GetStaticMethodID(hot_reloader_kt, "invalidateGroupsWithKey", "(I)V");
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (inv_key_mid) {
            env->CallStaticVoidMethod(hot_reloader_kt, inv_key_mid, static_cast<jint>(-3));
            if (!env->ExceptionCheck()) {
                triggered = true;
                LOGI("Called HotReloaderKt.invalidateGroupsWithKey(-3)");
            } else {
                env->ExceptionClear();
            }
        }
    }
    if (hot_reloader_kt) {
        env->DeleteLocalRef(hot_reloader_kt);
    }

    if (out_recomposed_count) *out_recomposed_count = recomposed_count;
    if (out_state_reset_count) *out_state_reset_count = state_reset_count;
    if (empty_slot_obj) env->DeleteLocalRef(empty_slot_obj);
    if (composable_lambda_cls) env->DeleteLocalRef(composable_lambda_cls);
    if (kotlin_func_cls) env->DeleteLocalRef(kotlin_func_cls);
    if (class_cls) env->DeleteLocalRef(class_cls);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return triggered || had_prior_compose_error;
}

bool trigger_activity_recreate(JNIEnv* env, jclass activity_thread_cls) {
    if (!activity_thread_cls) return false;
    jmethodID current_thread_mid = env->GetStaticMethodID(
        activity_thread_cls,
        "currentActivityThread",
        "()Landroid/app/ActivityThread;"
    );
    if (env->ExceptionCheck() || !current_thread_mid) {
        env->ExceptionClear();
        return false;
    }
    jobject act_thread = env->CallStaticObjectMethod(activity_thread_cls, current_thread_mid);
    if (env->ExceptionCheck() || !act_thread) {
        env->ExceptionClear();
        return false;
    }

    jfieldID activities_fid = env->GetFieldID(activity_thread_cls, "mActivities", "Landroid/util/ArrayMap;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        activities_fid = env->GetFieldID(activity_thread_cls, "mActivities", "Ljava/util/Map;");
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    jmethodID sched_relaunch_mid = env->GetMethodID(
        activity_thread_cls,
        "scheduleRelaunchActivity",
        "(Landroid/os/IBinder;)V"
    );
    if (env->ExceptionCheck()) env->ExceptionClear();

    bool recreated = false;
    if (activities_fid && sched_relaunch_mid) {
        jobject activities_map = env->GetObjectField(act_thread, activities_fid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            activities_map = nullptr;
        }
        if (activities_map) {
            jclass map_cls = env->FindClass("java/util/Map");
            jmethodID values_mid = map_cls ? env->GetMethodID(map_cls, "values", "()Ljava/util/Collection;") : nullptr;
            if (env->ExceptionCheck()) env->ExceptionClear();
            jobject values_col = values_mid ? env->CallObjectMethod(activities_map, values_mid) : nullptr;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                values_col = nullptr;
            }
            if (values_col) {
                jclass iterable_cls = env->FindClass("java/lang/Iterable");
                jclass iterator_cls = env->FindClass("java/util/Iterator");
                jmethodID iter_mid = iterable_cls ? env->GetMethodID(iterable_cls, "iterator", "()Ljava/util/Iterator;") : nullptr;
                jmethodID has_next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "hasNext", "()Z") : nullptr;
                jmethodID next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "next", "()Ljava/lang/Object;") : nullptr;

                jobject iter = iter_mid ? env->CallObjectMethod(values_col, iter_mid) : nullptr;
                while (iter && has_next_mid && env->CallBooleanMethod(iter, has_next_mid)) {
                    jobject record = env->CallObjectMethod(iter, next_mid);
                    if (!record) continue;
                    jclass rec_cls = env->GetObjectClass(record);
                    jfieldID stopped_fid = rec_cls ? env->GetFieldID(rec_cls, "stopped", "Z") : nullptr;
                    if (env->ExceptionCheck()) env->ExceptionClear();
                    jfieldID token_fid = rec_cls ? env->GetFieldID(rec_cls, "token", "Landroid/os/IBinder;") : nullptr;
                    if (env->ExceptionCheck()) env->ExceptionClear();

                    jboolean is_stopped = stopped_fid ? env->GetBooleanField(record, stopped_fid) : JNI_FALSE;
                    if (env->ExceptionCheck()) env->ExceptionClear();
                    jobject token = (!is_stopped && token_fid) ? env->GetObjectField(record, token_fid) : nullptr;
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        token = nullptr;
                    }
                    if (token) {
                        env->CallVoidMethod(act_thread, sched_relaunch_mid, token);
                        if (!env->ExceptionCheck()) {
                            recreated = true;
                            LOGI("Scheduled activity relaunch via ActivityThread.scheduleRelaunchActivity");
                        } else {
                            env->ExceptionClear();
                        }
                        env->DeleteLocalRef(token);
                    }
                    if (rec_cls) env->DeleteLocalRef(rec_cls);
                    env->DeleteLocalRef(record);
                }
                if (iter) env->DeleteLocalRef(iter);
                if (iterable_cls) env->DeleteLocalRef(iterable_cls);
                if (iterator_cls) env->DeleteLocalRef(iterator_cls);
                env->DeleteLocalRef(values_col);
            }
            if (map_cls) env->DeleteLocalRef(map_cls);
            env->DeleteLocalRef(activities_map);
        }
    }
    env->DeleteLocalRef(act_thread);
    if (env->ExceptionCheck()) env->ExceptionClear();
    return recreated;
}

void clear_matching_viewmodels_in_store(
    JNIEnv* env,
    jobject vm_store,
    jclass vm_store_cls,
    jclass vm_owner_cls,
    jclass vm_base_cls,
    jmethodID get_vm_store_mid,
    jmethodID vm_clear_mid,
    jclass map_cls,
    jclass class_cls,
    jmethodID get_name_mid,
    const std::vector<std::string>& target_vm_names,
    int depth,
    bool* out_cleared_root,
    bool* out_cleared_child
) {
    if (!vm_store || !vm_store_cls || !map_cls || depth > 3) return;

    jfieldID map_fid = env->GetFieldID(vm_store_cls, "map", "Ljava/util/Map;");
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        map_fid = env->GetFieldID(vm_store_cls, "mMap", "Ljava/util/HashMap;");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            map_fid = env->GetFieldID(vm_store_cls, "mMap", "Ljava/util/Map;");
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
    if (!map_fid) return;

    jobject store_map = env->GetObjectField(vm_store, map_fid);
    if (env->ExceptionCheck() || !store_map) {
        env->ExceptionClear();
        return;
    }

    jmethodID entry_set_mid = env->GetMethodID(map_cls, "entrySet", "()Ljava/util/Set;");
    jmethodID remove_mid = env->GetMethodID(map_cls, "remove", "(Ljava/lang/Object;)Ljava/lang/Object;");
    jmethodID values_mid = env->GetMethodID(map_cls, "values", "()Ljava/util/Collection;");
    if (env->ExceptionCheck()) env->ExceptionClear();

    jclass iterable_cls = env->FindClass("java/lang/Iterable");
    jclass iterator_cls = env->FindClass("java/util/Iterator");
    jclass entry_cls = env->FindClass("java/util/Map$Entry");
    jmethodID iter_mid = iterable_cls ? env->GetMethodID(iterable_cls, "iterator", "()Ljava/util/Iterator;") : nullptr;
    jmethodID has_next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "hasNext", "()Z") : nullptr;
    jmethodID next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "next", "()Ljava/lang/Object;") : nullptr;
    jmethodID get_key_mid = entry_cls ? env->GetMethodID(entry_cls, "getKey", "()Ljava/lang/Object;") : nullptr;
    jmethodID get_val_mid = entry_cls ? env->GetMethodID(entry_cls, "getValue", "()Ljava/lang/Object;") : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    jobject entry_set = entry_set_mid ? env->CallObjectMethod(store_map, entry_set_mid) : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        entry_set = nullptr;
    }

    std::vector<jobject> keys_to_remove;
    std::vector<jobject> vms_to_clear;

    if (entry_set && iter_mid && has_next_mid && next_mid && get_key_mid && get_val_mid) {
        jobject iter = env->CallObjectMethod(entry_set, iter_mid);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            iter = nullptr;
        }
        while (iter && env->CallBooleanMethod(iter, has_next_mid)) {
            jobject entry = env->CallObjectMethod(iter, next_mid);
            if (env->ExceptionCheck() || !entry) {
                env->ExceptionClear();
                continue;
            }
            jobject key_obj = env->CallObjectMethod(entry, get_key_mid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                key_obj = nullptr;
            }
            jobject vm_obj = env->CallObjectMethod(entry, get_val_mid);
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                vm_obj = nullptr;
            }
            if (vm_obj && class_cls && get_name_mid) {
                jclass vm_cls = env->GetObjectClass(vm_obj);
                jstring jname = vm_cls ? static_cast<jstring>(env->CallObjectMethod(vm_cls, get_name_mid)) : nullptr;
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    jname = nullptr;
                }
                std::string vm_name;
                if (jname) {
                    const char* chars = env->GetStringUTFChars(jname, nullptr);
                    if (chars) {
                        vm_name = chars;
                        env->ReleaseStringUTFChars(jname, chars);
                    }
                    env->DeleteLocalRef(jname);
                }

                if (!vm_name.empty() && contains_str(target_vm_names, vm_name)) {
                    if (key_obj) keys_to_remove.push_back(env->NewLocalRef(key_obj));
                    vms_to_clear.push_back(env->NewLocalRef(vm_obj));
                    if (depth == 0) {
                        if (out_cleared_root) *out_cleared_root = true;
                    } else {
                        if (out_cleared_child) *out_cleared_child = true;
                    }
                } else if (vm_cls && depth < 3 && values_mid) {
                    const char* child_field_names[] = {"owners", "viewModelStores", "mViewModelStores"};
                    const char* child_field_sigs[] = {"Ljava/util/Map;", "Ljava/util/HashMap;"};
                    for (const char* fname : child_field_names) {
                        jfieldID child_fid = nullptr;
                        for (const char* fsig : child_field_sigs) {
                            child_fid = env->GetFieldID(vm_cls, fname, fsig);
                            if (env->ExceptionCheck()) {
                                env->ExceptionClear();
                                child_fid = nullptr;
                            }
                            if (child_fid) break;
                        }
                        if (!child_fid) continue;
                        jobject child_map = env->GetObjectField(vm_obj, child_fid);
                        if (env->ExceptionCheck() || !child_map) {
                            env->ExceptionClear();
                            continue;
                        }
                        jobject child_vals = env->CallObjectMethod(child_map, values_mid);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            child_vals = nullptr;
                        }
                        if (child_vals) {
                            jobject child_iter = env->CallObjectMethod(child_vals, iter_mid);
                            if (env->ExceptionCheck()) {
                                env->ExceptionClear();
                                child_iter = nullptr;
                            }
                            while (child_iter && env->CallBooleanMethod(child_iter, has_next_mid)) {
                                jobject child_val = env->CallObjectMethod(child_iter, next_mid);
                                if (env->ExceptionCheck() || !child_val) {
                                    env->ExceptionClear();
                                    continue;
                                }
                                if (env->IsInstanceOf(child_val, vm_store_cls)) {
                                    clear_matching_viewmodels_in_store(
                                        env, child_val, vm_store_cls, vm_owner_cls, vm_base_cls,
                                        get_vm_store_mid, vm_clear_mid, map_cls, class_cls, get_name_mid,
                                        target_vm_names, depth + 1, out_cleared_root, out_cleared_child
                                    );
                                } else if (vm_owner_cls && get_vm_store_mid &&
                                           env->IsInstanceOf(child_val, vm_owner_cls)) {
                                    jobject nested_store = env->CallObjectMethod(child_val, get_vm_store_mid);
                                    if (env->ExceptionCheck()) {
                                        env->ExceptionClear();
                                        nested_store = nullptr;
                                    }
                                    if (nested_store) {
                                        clear_matching_viewmodels_in_store(
                                            env, nested_store, vm_store_cls, vm_owner_cls, vm_base_cls,
                                            get_vm_store_mid, vm_clear_mid, map_cls, class_cls, get_name_mid,
                                            target_vm_names, depth + 1, out_cleared_root, out_cleared_child
                                        );
                                        env->DeleteLocalRef(nested_store);
                                    }
                                }
                                env->DeleteLocalRef(child_val);
                            }
                            if (child_iter) env->DeleteLocalRef(child_iter);
                            env->DeleteLocalRef(child_vals);
                        }
                        env->DeleteLocalRef(child_map);
                    }
                }
                if (vm_cls) env->DeleteLocalRef(vm_cls);
            }
            if (key_obj) env->DeleteLocalRef(key_obj);
            if (vm_obj) env->DeleteLocalRef(vm_obj);
            env->DeleteLocalRef(entry);
        }
        if (iter) env->DeleteLocalRef(iter);
    }

    for (jobject k : keys_to_remove) {
        if (remove_mid) {
            jobject removed = env->CallObjectMethod(store_map, remove_mid, k);
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (removed) env->DeleteLocalRef(removed);
        }
        env->DeleteLocalRef(k);
    }

    for (jobject v : vms_to_clear) {
        if (vm_clear_mid) {
            env->CallVoidMethod(v, vm_clear_mid);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        LOGI("Cleared edited ViewModel instance from ViewModelStore (depth=%d)", depth);
        env->DeleteLocalRef(v);
    }

    if (entry_set) env->DeleteLocalRef(entry_set);
    if (iterable_cls) env->DeleteLocalRef(iterable_cls);
    if (iterator_cls) env->DeleteLocalRef(iterator_cls);
    if (entry_cls) env->DeleteLocalRef(entry_cls);
    env->DeleteLocalRef(store_map);
}

void check_and_record_viewmodel_candidate(
    JNIEnv* env,
    jobject class_loader,
    jmethodID find_loaded_class_mid,
    jclass vm_base_cls,
    const std::string& candidate_name,
    std::vector<std::string>& edited_vm_names
) {
    if (!vm_base_cls || !class_loader || !find_loaded_class_mid || candidate_name.empty()) return;
    if (contains_str(edited_vm_names, candidate_name)) return;
    jstring jcand = env->NewStringUTF(candidate_name.c_str());
    jclass cand_cls = static_cast<jclass>(
        env->CallObjectMethod(class_loader, find_loaded_class_mid, jcand)
    );
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        cand_cls = nullptr;
    }
    env->DeleteLocalRef(jcand);
    if (cand_cls) {
        if (env->IsAssignableFrom(cand_cls, vm_base_cls)) {
            edited_vm_names.push_back(candidate_name);
        }
        env->DeleteLocalRef(cand_cls);
    }
}

void collect_edited_viewmodel_names_from_binary_name(
    JNIEnv* env,
    jobject class_loader,
    jmethodID find_loaded_class_mid,
    jclass vm_base_cls,
    const std::string& binary_name,
    std::vector<std::string>& edited_vm_names
) {
    if (!vm_base_cls || binary_name.empty()) return;
    size_t dollar_pos = binary_name.find('$');
    std::string base_name = (dollar_pos != std::string::npos)
        ? binary_name.substr(0, dollar_pos)
        : binary_name;
    check_and_record_viewmodel_candidate(
        env, class_loader, find_loaded_class_mid, vm_base_cls, base_name, edited_vm_names
    );
    if (base_name.size() > 2 && base_name.compare(base_name.size() - 2, 2, "Kt") == 0) {
        std::string stem_name = base_name.substr(0, base_name.size() - 2);
        check_and_record_viewmodel_candidate(
            env, class_loader, find_loaded_class_mid, vm_base_cls, stem_name, edited_vm_names
        );
    }
}

void clear_edited_viewmodels(
    JNIEnv* env,
    jclass activity_thread_cls,
    jobject class_loader,
    jmethodID load_class_mid,
    const std::vector<std::string>& target_vm_names,
    bool* out_cleared_root,
    bool* out_cleared_child
) {
    if (out_cleared_root) *out_cleared_root = false;
    if (out_cleared_child) *out_cleared_child = false;
    if (!activity_thread_cls || !class_loader || !load_class_mid || target_vm_names.empty()) return;

    jclass vm_owner_cls = load_app_class(
        env, class_loader, load_class_mid, "androidx.lifecycle.ViewModelStoreOwner"
    );
    jclass vm_store_cls = load_app_class(
        env, class_loader, load_class_mid, "androidx.lifecycle.ViewModelStore"
    );
    jclass vm_base_cls = load_app_class(
        env, class_loader, load_class_mid, "androidx.lifecycle.ViewModel"
    );
    if (!vm_owner_cls || !vm_store_cls || !vm_base_cls) {
        if (vm_owner_cls) env->DeleteLocalRef(vm_owner_cls);
        if (vm_store_cls) env->DeleteLocalRef(vm_store_cls);
        if (vm_base_cls) env->DeleteLocalRef(vm_base_cls);
        return;
    }

    jmethodID get_vm_store_mid = env->GetMethodID(
        vm_owner_cls, "getViewModelStore", "()Landroidx/lifecycle/ViewModelStore;"
    );
    if (env->ExceptionCheck()) env->ExceptionClear();

    jmethodID vm_clear_mid = nullptr;
    const char* clear_names[] = {
        "clear$lifecycle_viewmodel",
        "clear$lifecycle_viewmodel_release",
        "clear",
        "onCleared"
    };
    for (const char* cname : clear_names) {
        vm_clear_mid = env->GetMethodID(vm_base_cls, cname, "()V");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            vm_clear_mid = nullptr;
        }
        if (vm_clear_mid) break;
    }

    jmethodID current_thread_mid = env->GetStaticMethodID(
        activity_thread_cls, "currentActivityThread", "()Landroid/app/ActivityThread;"
    );
    if (env->ExceptionCheck()) env->ExceptionClear();
    jobject act_thread = current_thread_mid
        ? env->CallStaticObjectMethod(activity_thread_cls, current_thread_mid)
        : nullptr;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        act_thread = nullptr;
    }

    if (act_thread && get_vm_store_mid) {
        jfieldID activities_fid = env->GetFieldID(activity_thread_cls, "mActivities", "Landroid/util/ArrayMap;");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            activities_fid = env->GetFieldID(activity_thread_cls, "mActivities", "Ljava/util/Map;");
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        jobject activities_map = activities_fid ? env->GetObjectField(act_thread, activities_fid) : nullptr;
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            activities_map = nullptr;
        }
        if (activities_map) {
            jclass map_cls = env->FindClass("java/util/Map");
            jclass class_cls = env->FindClass("java/lang/Class");
            jmethodID get_name_mid = class_cls ? env->GetMethodID(class_cls, "getName", "()Ljava/lang/String;") : nullptr;
            jmethodID values_mid = map_cls ? env->GetMethodID(map_cls, "values", "()Ljava/util/Collection;") : nullptr;
            if (env->ExceptionCheck()) env->ExceptionClear();
            jobject values_col = values_mid ? env->CallObjectMethod(activities_map, values_mid) : nullptr;
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                values_col = nullptr;
            }
            if (values_col) {
                jclass iterable_cls = env->FindClass("java/lang/Iterable");
                jclass iterator_cls = env->FindClass("java/util/Iterator");
                jmethodID iter_mid = iterable_cls ? env->GetMethodID(iterable_cls, "iterator", "()Ljava/util/Iterator;") : nullptr;
                jmethodID has_next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "hasNext", "()Z") : nullptr;
                jmethodID next_mid = iterator_cls ? env->GetMethodID(iterator_cls, "next", "()Ljava/lang/Object;") : nullptr;

                jobject iter = iter_mid ? env->CallObjectMethod(values_col, iter_mid) : nullptr;
                while (iter && has_next_mid && env->CallBooleanMethod(iter, has_next_mid)) {
                    jobject record = env->CallObjectMethod(iter, next_mid);
                    if (!record) continue;
                    jclass rec_cls = env->GetObjectClass(record);
                    jfieldID activity_fid = rec_cls
                        ? env->GetFieldID(rec_cls, "activity", "Landroid/app/Activity;")
                        : nullptr;
                    if (env->ExceptionCheck()) env->ExceptionClear();
                    jobject activity_obj = activity_fid ? env->GetObjectField(record, activity_fid) : nullptr;
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                        activity_obj = nullptr;
                    }
                    if (activity_obj && env->IsInstanceOf(activity_obj, vm_owner_cls)) {
                        jobject root_store = env->CallObjectMethod(activity_obj, get_vm_store_mid);
                        if (env->ExceptionCheck()) {
                            env->ExceptionClear();
                            root_store = nullptr;
                        }
                        if (root_store) {
                            clear_matching_viewmodels_in_store(
                                env, root_store, vm_store_cls, vm_owner_cls, vm_base_cls,
                                get_vm_store_mid, vm_clear_mid, map_cls, class_cls, get_name_mid,
                                target_vm_names, 0, out_cleared_root, out_cleared_child
                            );
                            env->DeleteLocalRef(root_store);
                        }
                    }
                    if (activity_obj) env->DeleteLocalRef(activity_obj);
                    if (rec_cls) env->DeleteLocalRef(rec_cls);
                    env->DeleteLocalRef(record);
                }
                if (iter) env->DeleteLocalRef(iter);
                if (iterable_cls) env->DeleteLocalRef(iterable_cls);
                if (iterator_cls) env->DeleteLocalRef(iterator_cls);
                env->DeleteLocalRef(values_col);
            }
            if (class_cls) env->DeleteLocalRef(class_cls);
            if (map_cls) env->DeleteLocalRef(map_cls);
            env->DeleteLocalRef(activities_map);
        }
        env->DeleteLocalRef(act_thread);
    }

    env->DeleteLocalRef(vm_owner_cls);
    env->DeleteLocalRef(vm_store_cls);
    env->DeleteLocalRef(vm_base_cls);
    if (env->ExceptionCheck()) env->ExceptionClear();
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Agent_OnAttach(JavaVM* vm, char* options, void* reserved) {
    (void)reserved;
    LOGI("Debroid JVMTI agent attaching, options: %s", options ? options : "(null)");

    std::string manifest_path = (options && strlen(options) > 0) ? options : "";
    std::string result_path = "result.txt";
    size_t last_slash = manifest_path.rfind('/');
    if (last_slash != std::string::npos) {
        result_path = manifest_path.substr(0, last_slash + 1) + "result.txt";
    }

    std::string combined_dex_path;
    std::vector<ClassPayload> class_payloads;
    std::vector<std::string> reinit_clinit_classes;
    std::vector<jint> reset_scope_keys;
    std::vector<std::string> reset_scope_classes;
    std::vector<jint> changed_scope_keys;
    std::vector<std::string> invalidate_all_scope_classes;
    std::vector<StaticFieldUpdate> static_field_updates;
    int added_synthetics_delta = 0;

    std::ifstream manifest_file(manifest_path);
    if (!manifest_file.is_open()) {
        write_result(result_path, "status=ERROR code=MANIFEST_NOT_FOUND msg=Failed_to_open_manifest\n");
        return -1;
    }

    std::string line;
    while (std::getline(manifest_file, line)) {
        while (!line.empty() && (line.back() == '\r' || line.back() == '\n')) {
            line.pop_back();
        }
        if (line.rfind("combined_dex=", 0) == 0) {
            combined_dex_path = line.substr(13);
        } else if (line.rfind("added_synthetics=", 0) == 0) {
            added_synthetics_delta = static_cast<int>(strtol(line.substr(17).c_str(), nullptr, 10));
        } else if (line.rfind("class=", 0) == 0) {
            std::string class_info = line.substr(6);
            size_t pipe_pos = class_info.find('|');
            if (pipe_pos != std::string::npos) {
                std::string name = class_info.substr(0, pipe_pos);
                std::string path = class_info.substr(pipe_pos + 1);
                class_payloads.push_back({name, path, false});
            }
        } else if (line.rfind("synth_class=", 0) == 0) {
            std::string class_info = line.substr(12);
            size_t pipe_pos = class_info.find('|');
            if (pipe_pos != std::string::npos) {
                std::string name = class_info.substr(0, pipe_pos);
                std::string path = class_info.substr(pipe_pos + 1);
                class_payloads.push_back({name, path, true});
            }
        } else if (line.rfind("reinit_clinit=", 0) == 0) {
            reinit_clinit_classes.push_back(line.substr(14));
        } else if (line.rfind("reset_scope_key=", 0) == 0) {
            jint key = static_cast<jint>(strtol(line.substr(16).c_str(), nullptr, 10));
            reset_scope_keys.push_back(key);
        } else if (line.rfind("reset_scope_class=", 0) == 0) {
            reset_scope_classes.push_back(line.substr(18));
        } else if (line.rfind("changed_scope_key=", 0) == 0) {
            jint ckey = static_cast<jint>(strtol(line.substr(18).c_str(), nullptr, 10));
            changed_scope_keys.push_back(ckey);
        } else if (line.rfind("invalidate_all_scopes=", 0) == 0) {
            invalidate_all_scope_classes.push_back(line.substr(22));
        } else if (line.rfind("static_field=", 0) == 0) {
            std::string raw = line.substr(13);
            size_t p1 = raw.find('|');
            size_t p2 = (p1 != std::string::npos) ? raw.find('|', p1 + 1) : std::string::npos;
            size_t p3 = (p2 != std::string::npos) ? raw.find('|', p2 + 1) : std::string::npos;
            if (p1 != std::string::npos && p2 != std::string::npos && p3 != std::string::npos) {
                static_field_updates.push_back({
                    raw.substr(0, p1),
                    raw.substr(p1 + 1, p2 - p1 - 1),
                    raw.substr(p2 + 1, p3 - p2 - 1),
                    raw.substr(p3 + 1)
                });
            }
        }
    }
    manifest_file.close();

    jvmtiEnv* jvmti = nullptr;
    jint rc = vm->GetEnv(reinterpret_cast<void**>(&jvmti), JVMTI_VERSION_1_2);
    if (rc != JNI_OK || !jvmti) {
        write_result(result_path, "status=ERROR code=JVMTI_INIT_FAILED msg=GetEnv_failed\n");
        return -1;
    }

    jvmtiCapabilities caps;
    memset(&caps, 0, sizeof(caps));
    caps.can_redefine_classes = 1;
    jvmtiError capErr = jvmti->AddCapabilities(&caps);
    if (capErr != JVMTI_ERROR_NONE) {
        LOGE("AddCapabilities can_redefine_classes returned: %d", capErr);
    }

    JNIEnv* env = nullptr;
    rc = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (rc != JNI_OK || !env) {
        rc = vm->AttachCurrentThread(&env, nullptr);
        if (rc != JNI_OK || !env) {
            write_result(result_path, "status=ERROR code=JNI_ATTACH_FAILED msg=AttachCurrentThread_failed\n");
            return -1;
        }
    }

    // Resolve Application
    jobject app_obj = nullptr;
    jclass activity_thread_cls = env->FindClass("android/app/ActivityThread");
    if (activity_thread_cls) {
        jmethodID current_app_mid = env->GetStaticMethodID(activity_thread_cls, "currentApplication", "()Landroid/app/Application;");
        if (current_app_mid) {
            app_obj = env->CallStaticObjectMethod(activity_thread_cls, current_app_mid);
        }
        if (!app_obj) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            jmethodID current_thread_mid = env->GetStaticMethodID(activity_thread_cls, "currentActivityThread", "()Landroid/app/ActivityThread;");
            if (current_thread_mid) {
                jobject act_thread = env->CallStaticObjectMethod(activity_thread_cls, current_thread_mid);
                if (act_thread) {
                    jmethodID get_app_mid = env->GetMethodID(activity_thread_cls, "getApplication", "()Landroid/app/Application;");
                    if (get_app_mid) {
                        app_obj = env->CallObjectMethod(act_thread, get_app_mid);
                    }
                    env->DeleteLocalRef(act_thread);
                }
            }
        }
    }
    if (env->ExceptionCheck()) env->ExceptionClear();

    // Resolve ClassLoader
    jobject class_loader = nullptr;
    if (app_obj) {
        jclass context_cls = env->FindClass("android/content/Context");
        if (context_cls) {
            jmethodID get_cl_mid = env->GetMethodID(context_cls, "getClassLoader", "()Ljava/lang/ClassLoader;");
            if (get_cl_mid) {
                class_loader = env->CallObjectMethod(app_obj, get_cl_mid);
            }
            env->DeleteLocalRef(context_cls);
        }
    }
    if (!class_loader) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        jclass thread_cls = env->FindClass("java/lang/Thread");
        if (thread_cls) {
            jmethodID curr_thread_mid = env->GetStaticMethodID(thread_cls, "currentThread", "()Ljava/lang/Thread;");
            if (curr_thread_mid) {
                jobject curr_thread = env->CallStaticObjectMethod(thread_cls, curr_thread_mid);
                if (curr_thread) {
                    jmethodID get_ccl_mid = env->GetMethodID(thread_cls, "getContextClassLoader", "()Ljava/lang/ClassLoader;");
                    if (get_ccl_mid) {
                        class_loader = env->CallObjectMethod(curr_thread, get_ccl_mid);
                    }
                    env->DeleteLocalRef(curr_thread);
                }
            }
            env->DeleteLocalRef(thread_cls);
        }
    }
    if (env->ExceptionCheck()) env->ExceptionClear();

    // Partition classes via ClassLoader.findLoadedClass (+ Class.forName(..., false) for existing unloaded APK classes)
    jclass cl_cls = env->FindClass("java/lang/ClassLoader");
    jclass jclass_cls = env->FindClass("java/lang/Class");
    jmethodID find_loaded_class_mid = cl_cls ? env->GetMethodID(cl_cls, "findLoadedClass", "(Ljava/lang/String;)Ljava/lang/Class;") : nullptr;
    jmethodID load_class_mid = cl_cls ? env->GetMethodID(cl_cls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;") : nullptr;
    jmethodID for_name_mid = jclass_cls
        ? env->GetStaticMethodID(jclass_cls, "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;")
        : nullptr;
    if (env->ExceptionCheck()) env->ExceptionClear();

    struct LoadedClassEntry {
        jclass klass;
        std::string binary_name;
        std::string dex_path;
    };
    std::vector<LoadedClassEntry> loaded_classes;
    std::vector<std::string> new_dex_paths;
    int new_classes_count = 0;

    for (const auto& payload : class_payloads) {
        if (payload.dex_path.empty()) {
            new_classes_count++;
            continue;
        }
        jclass loaded_cls = nullptr;
        if (!payload.is_d8_synthetic && class_loader && find_loaded_class_mid) {
            jstring jname = env->NewStringUTF(payload.binary_name.c_str());
            loaded_cls = static_cast<jclass>(env->CallObjectMethod(class_loader, find_loaded_class_mid, jname));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                loaded_cls = nullptr;
            }
            if (loaded_cls == nullptr && for_name_mid && jclass_cls) {
                loaded_cls = static_cast<jclass>(
                    env->CallStaticObjectMethod(jclass_cls, for_name_mid, jname, JNI_FALSE, class_loader)
                );
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    loaded_cls = nullptr;
                }
            }
            env->DeleteLocalRef(jname);
        }

        if (loaded_cls != nullptr) {
            loaded_classes.push_back({loaded_cls, payload.binary_name, payload.dex_path});
        } else {
            new_classes_count++;
            if (!contains_str(new_dex_paths, payload.dex_path)) {
                new_dex_paths.push_back(payload.dex_path);
            }
        }
    }
    if (jclass_cls) env->DeleteLocalRef(jclass_cls);
    int total_added_count = new_classes_count + (added_synthetics_delta > 0 ? added_synthetics_delta : 0);

    // Add new classes dex path(s) to BaseDexClassLoader (supports per-class dex list or combined_dex)
    std::string dex_paths_to_add;
    if (!new_dex_paths.empty()) {
        for (size_t i = 0; i < new_dex_paths.size(); i++) {
            if (i > 0) dex_paths_to_add += ":";
            dex_paths_to_add += new_dex_paths[i];
        }
    } else if (!combined_dex_path.empty() && (new_classes_count > 0 || loaded_classes.empty())) {
        dex_paths_to_add = combined_dex_path;
    }

    if (!dex_paths_to_add.empty() && class_loader) {
        jclass base_dex_cl_cls = env->FindClass("dalvik/system/BaseDexClassLoader");
        if (base_dex_cl_cls) {
            jmethodID add_dex_path_mid = env->GetMethodID(base_dex_cl_cls, "addDexPath", "(Ljava/lang/String;)V");
            if (add_dex_path_mid) {
                jstring jdex = env->NewStringUTF(dex_paths_to_add.c_str());
                env->CallVoidMethod(class_loader, add_dex_path_mid, jdex);
                if (env->ExceptionCheck()) {
                    LOGE("addDexPath threw exception");
                    env->ExceptionClear();
                } else {
                    LOGI("addDexPath successfully called for %zu new dex file(s)", new_dex_paths.empty() ? 1 : new_dex_paths.size());
                }
                env->DeleteLocalRef(jdex);
            }
            env->DeleteLocalRef(base_dex_cl_cls);
        }
    }

    // Resolve structural redefinition extension function once
    typedef jvmtiError (JNICALL *ArtStructuralRedefineFunc)(jvmtiEnv*, jint, const jvmtiClassDefinition*);
    ArtStructuralRedefineFunc structural_redefine_fn = nullptr;
    {
        jint ext_count = 0;
        jvmtiExtensionFunctionInfo* ext_funcs = nullptr;
        if (jvmti->GetExtensionFunctions(&ext_count, &ext_funcs) == JVMTI_ERROR_NONE && ext_funcs) {
            for (int i = 0; i < ext_count; i++) {
                if (ext_funcs[i].id &&
                    (strcmp(ext_funcs[i].id, "com.android.art.class.structurally_redefine_classes") == 0 ||
                     strcmp(ext_funcs[i].id, "com.android.art.class.structural_redefine_classes") == 0)) {
                    structural_redefine_fn = reinterpret_cast<ArtStructuralRedefineFunc>(ext_funcs[i].func);
                    break;
                }
            }
            jvmti->Deallocate(reinterpret_cast<unsigned char*>(ext_funcs));
        }
    }

    int redefined_count = 0;
    bool used_structural = false;

    for (auto& item : loaded_classes) {
        jclass klass = item.klass;
        const std::string& dex_path = item.dex_path;

        FILE* fp = fopen(dex_path.c_str(), "rb");
        if (!fp) {
            LOGE("Failed to open dex file: %s", dex_path.c_str());
            continue;
        }
        fseek(fp, 0, SEEK_END);
        long sz = ftell(fp);
        fseek(fp, 0, SEEK_SET);
        std::vector<unsigned char> dex_bytes(sz);
        fread(dex_bytes.data(), 1, sz, fp);
        fclose(fp);

        jvmtiClassDefinition def;
        def.klass = klass;
        def.class_byte_count = static_cast<jint>(dex_bytes.size());
        def.class_bytes = dex_bytes.data();

        jvmtiError redefErr = jvmti->RedefineClasses(1, &def);
        if (redefErr == JVMTI_ERROR_NONE) {
            redefined_count++;
            LOGI("RedefineClasses succeeded for %s", item.binary_name.c_str());
        } else {
            LOGI("Standard RedefineClasses for %s returned error: %d, attempting structural redefine",
                 item.binary_name.c_str(), redefErr);
        bool structuralApplied = false;
        jvmtiError finalErr = redefErr;
        if (structural_redefine_fn) {
            jvmtiError sErr = structural_redefine_fn(jvmti, 1, &def);
            if (sErr == JVMTI_ERROR_NONE) {
                structuralApplied = true;
                used_structural = true;
                redefined_count++;
                LOGI("Structural redefinition succeeded for %s!", item.binary_name.c_str());
            } else {
                finalErr = sErr;
                LOGE("Structural redefinition for %s failed with error: %d", item.binary_name.c_str(), sErr);
            }
        }

        if (!structuralApplied) {
            size_t last_dot = item.binary_name.rfind('.');
            std::string short_cls = (last_dot != std::string::npos)
                ? item.binary_name.substr(last_dot + 1)
                : item.binary_name;
            char buffer[256];
            snprintf(buffer, sizeof(buffer),
                     "status=STRUCTURAL_INCOMPATIBLE reason=JVMTI_ERROR_%d:%s\n",
                     finalErr, short_cls.c_str());
            write_result(result_path, buffer);
                for (auto& entry : loaded_classes) {
                    env->DeleteLocalRef(entry.klass);
                }
                if (activity_thread_cls) env->DeleteLocalRef(activity_thread_cls);
                if (cl_cls) env->DeleteLocalRef(cl_cls);
                if (class_loader) env->DeleteLocalRef(class_loader);
                if (app_obj) env->DeleteLocalRef(app_obj);
                return 0;
            }
        }
    }

    jclass activity_base_cls = env->FindClass("android/app/Activity");
    if (env->ExceptionCheck()) env->ExceptionClear();
    jclass view_base_cls = env->FindClass("android/view/View");
    if (env->ExceptionCheck()) env->ExceptionClear();
    jclass vm_base_cls = load_app_class(env, class_loader, load_class_mid, "androidx.lifecycle.ViewModel");
    if (env->ExceptionCheck()) env->ExceptionClear();

    bool activity_or_view_edited = false;
    bool has_composable_singleton_edit = false;
    std::vector<std::string> redefined_prefixes;
    std::vector<std::string> edited_vm_names;
    std::vector<std::string> statics_rerun_classes;
    std::string runtime_error;

    // Include all patched classes (both redefined and newly added, mapped back to source names)
    // in redefined_prefixes so stack trace attribution always prefers user code over framework frames.
    for (const auto& payload : class_payloads) {
        std::string clean_name = strip_hr_suffix(payload.binary_name);
        if (!clean_name.empty() && !contains_str(redefined_prefixes, clean_name)) {
            redefined_prefixes.push_back(clean_name);
        }
        size_t dollar_pos = clean_name.find('$');
        if (dollar_pos != std::string::npos) {
            std::string outer = clean_name.substr(0, dollar_pos);
            if (!outer.empty() && !contains_str(redefined_prefixes, outer)) {
                redefined_prefixes.push_back(outer);
            }
        }
    }

    // Re-run <clinit> ONLY for classes explicitly listed by the host in reinit_clinit=.
    for (auto& item : loaded_classes) {
        if (!contains_str(redefined_prefixes, item.binary_name)) {
            redefined_prefixes.push_back(item.binary_name);
        }
        size_t cs_pos = item.binary_name.find("ComposableSingletons$");
        bool should_reinit = contains_str(reinit_clinit_classes, item.binary_name);
        if (cs_pos != std::string::npos) {
            has_composable_singleton_edit = true;
            std::string outer_prefix = item.binary_name.substr(0, cs_pos) +
                                       item.binary_name.substr(cs_pos + strlen("ComposableSingletons$"));
            if (changed_scope_keys.empty() && reset_scope_keys.empty()) {
                if (!contains_str(redefined_prefixes, outer_prefix)) {
                    redefined_prefixes.push_back(outer_prefix);
                }
                if (!contains_str(invalidate_all_scope_classes, outer_prefix)) {
                    invalidate_all_scope_classes.push_back(outer_prefix);
                }
            }
        } else if (should_reinit) {
            size_t dollar_pos = item.binary_name.find('$');
            if (dollar_pos != std::string::npos) {
                std::string outer = item.binary_name.substr(0, dollar_pos);
                if (!contains_str(redefined_prefixes, outer)) {
                    redefined_prefixes.push_back(outer);
                }
            }
        }
        if (should_reinit) {
            jclass target_cls = load_app_class(env, class_loader, load_class_mid, item.binary_name.c_str());
            if (!target_cls) target_cls = item.klass;
            jmethodID clinit_mid = env->GetStaticMethodID(target_cls, "<clinit>", "()V");
            if (env->ExceptionCheck()) env->ExceptionClear();
            if (clinit_mid) {
                env->CallStaticVoidMethod(target_cls, clinit_mid);
                if (env->ExceptionCheck()) {
                    jthrowable clinit_exc = env->ExceptionOccurred();
                    env->ExceptionClear();
                    if (clinit_exc) {
                        if (runtime_error.empty()) {
                            runtime_error = format_java_throwable(env, clinit_exc, redefined_prefixes);
                        }
                        env->DeleteLocalRef(clinit_exc);
                    }
                    LOGE("Exception re-running <clinit> on %s", item.binary_name.c_str());
                } else {
                    if (!contains_str(statics_rerun_classes, item.binary_name)) {
                        statics_rerun_classes.push_back(item.binary_name);
                    }
                    LOGI("Re-initialized <clinit> on %s", item.binary_name.c_str());
                }
            }
            if (target_cls != item.klass) {
                env->DeleteLocalRef(target_cls);
            }
        }
        if ((activity_base_cls && env->IsAssignableFrom(item.klass, activity_base_cls)) ||
            (view_base_cls && env->IsAssignableFrom(item.klass, view_base_cls))) {
            activity_or_view_edited = true;
        }
        if (vm_base_cls) {
            if (env->IsAssignableFrom(item.klass, vm_base_cls)) {
                if (!contains_str(edited_vm_names, item.binary_name)) {
                    edited_vm_names.push_back(item.binary_name);
                }
            } else {
                collect_edited_viewmodel_names_from_binary_name(
                    env, class_loader, find_loaded_class_mid, vm_base_cls, item.binary_name, edited_vm_names
                );
            }
        }
    }
    if (vm_base_cls) {
        for (const auto& payload : class_payloads) {
            collect_edited_viewmodel_names_from_binary_name(
                env, class_loader, find_loaded_class_mid, vm_base_cls, payload.binary_name, edited_vm_names
            );
        }
    }
    if (activity_base_cls) env->DeleteLocalRef(activity_base_cls);
    if (view_base_cls) env->DeleteLocalRef(view_base_cls);
    if (vm_base_cls) env->DeleteLocalRef(vm_base_cls);

    if (!edited_vm_names.empty()) {
        bool cleared_root_vm = false;
        bool cleared_child_vm = false;
        clear_edited_viewmodels(
            env,
            activity_thread_cls,
            class_loader,
            load_class_mid,
            edited_vm_names,
            &cleared_root_vm,
            &cleared_child_vm
        );
        if (cleared_root_vm) {
            activity_or_view_edited = true;
        }
    }

    // Apply ConstantValue static field updates
    for (const auto& u : static_field_updates) {
        if (!contains_str(redefined_prefixes, u.class_name)) {
            redefined_prefixes.push_back(u.class_name);
        }
        jclass target_cls = nullptr;
        bool owned_ref = false;
        for (const auto& item : loaded_classes) {
            if (item.binary_name == u.class_name) {
                target_cls = item.klass;
                break;
            }
        }
        if (!target_cls && class_loader && find_loaded_class_mid) {
            jstring jname = env->NewStringUTF(u.class_name.c_str());
            target_cls = static_cast<jclass>(env->CallObjectMethod(class_loader, find_loaded_class_mid, jname));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                target_cls = nullptr;
            }
            env->DeleteLocalRef(jname);
            owned_ref = (target_cls != nullptr);
        }
        if (target_cls) {
            apply_static_field_update(env, target_cls, u);
            if (!contains_str(statics_rerun_classes, u.class_name)) {
                statics_rerun_classes.push_back(u.class_name);
            }
            if (owned_ref) {
                env->DeleteLocalRef(target_cls);
            }
        }
    }

    // UI Refresh
    std::string ui_mode = "NONE";
    bool matched_compose_scope = false;
    jlong initial_change_count = 0;
    int recomposed_count = 0;
    int state_reset_count = 0;
    std::vector<RecomposerRecoveryWatch> recovery_watches;

    if (activity_or_view_edited && trigger_activity_recreate(env, activity_thread_cls)) {
        ui_mode = "ACTIVITY_RECREATE";
    } else {
        bool composeSuccess = trigger_compose_hot_reload(
            env,
            class_loader,
            load_class_mid,
            redefined_prefixes,
            reset_scope_keys,
            reset_scope_classes,
            changed_scope_keys,
            invalidate_all_scope_classes,
            &matched_compose_scope,
            &initial_change_count,
            &recomposed_count,
            &state_reset_count,
            recovery_watches
        );
        if (composeSuccess) {
            ui_mode = "COMPOSE_HOT_RELOAD";
        } else if (trigger_activity_recreate(env, activity_thread_cls)) {
            ui_mode = "ACTIVITY_RECREATE";
        } else if (app_obj) {
            jclass looperClass = env->FindClass("android/os/Looper");
            jmethodID getMainLooperMid = looperClass
                ? env->GetStaticMethodID(looperClass, "getMainLooper", "()Landroid/os/Looper;")
                : nullptr;
            jobject mainLooper = getMainLooperMid ? env->CallStaticObjectMethod(looperClass, getMainLooperMid) : nullptr;
            if (mainLooper) {
                ui_mode = "ACTIVITY_RECREATE";
                env->DeleteLocalRef(mainLooper);
            }
            if (looperClass) env->DeleteLocalRef(looperClass);
        }
    }
    if (env->ExceptionCheck()) env->ExceptionClear();

    const char* mode_str = used_structural ? "JVMTI_STRUCTURAL_SWAP" : "JVMTI_HOT_SWAP";
    int statics_rerun_count = static_cast<int>(statics_rerun_classes.size());
    char buffer[384];
    snprintf(buffer, sizeof(buffer),
             "status=OK mode=%s redefined=%d added=%d ui=%s recomposed=%d state_reset=%d statics_rerun=%d\n",
             mode_str, redefined_count, total_added_count, ui_mode.c_str(),
             recomposed_count, state_reset_count, statics_rerun_count);
    std::string base_result(buffer);

    for (auto& entry : loaded_classes) {
        env->DeleteLocalRef(entry.klass);
    }
    if (activity_thread_cls) env->DeleteLocalRef(activity_thread_cls);
    if (cl_cls) env->DeleteLocalRef(cl_cls);
    if (app_obj) env->DeleteLocalRef(app_obj);

    // Agent_OnAttach is invoked on the main UI thread (ActivityThread.handleAttachAgent).
    // Free the main thread immediately so Choreographer.doFrame can execute the recomposition pass,
    // while a detached worker thread awaits the recomposition result and writes result.txt.
    if (ui_mode == "COMPOSE_HOT_RELOAD" && runtime_error.empty() && class_loader != nullptr) {
        jobject global_class_loader = env->NewGlobalRef(class_loader);
        env->DeleteLocalRef(class_loader);
        std::thread([vm, global_class_loader, load_class_mid, redefined_prefixes, initial_change_count,
                     recovery_watches = std::move(recovery_watches), result_path, base_result]() {
            JNIEnv* thread_env = nullptr;
            std::string async_error;
            bool recovery_confirmed = false;
            if (vm->AttachCurrentThreadAsDaemon(&thread_env, nullptr) == JNI_OK && thread_env != nullptr) {
                async_error = await_compose_recomposition_error(
                    thread_env,
                    global_class_loader,
                    load_class_mid,
                    redefined_prefixes,
                    initial_change_count,
                    recovery_watches,
                    &recovery_confirmed
                );
                if (!async_error.empty()) {
                    LOGE("Captured Compose recomposition error: %s", async_error.c_str());
                }
                for (const auto& watch : recovery_watches) {
                    thread_env->DeleteGlobalRef(watch.info);
                    thread_env->DeleteGlobalRef(watch.prior_error);
                    thread_env->DeleteGlobalRef(watch.roots);
                }
                if (global_class_loader) {
                    thread_env->DeleteGlobalRef(global_class_loader);
                }
                vm->DetachCurrentThread();
            }
            std::string final_content = base_result;
            if (!async_error.empty()) {
                final_content += "runtime_error=" + async_error + "\n";
            } else if (!recovery_watches.empty() && !recovery_confirmed) {
                LOGE("Could not confirm Compose recovery after prior error");
                final_content =
                    "status=ERROR code=COMPOSE_NO_FRAME "
                    "msg=Compose_recovery_unconfirmed._Relaunch_the_app_if_input_remains_paused.\n";
            }
            write_result(result_path, final_content);
        }).detach();
        return 0;
    }

    for (const auto& watch : recovery_watches) {
        env->DeleteGlobalRef(watch.info);
        env->DeleteGlobalRef(watch.prior_error);
        env->DeleteGlobalRef(watch.roots);
    }
    if (class_loader) env->DeleteLocalRef(class_loader);
    if (!runtime_error.empty()) {
        base_result += "runtime_error=" + runtime_error + "\n";
    }
    write_result(result_path, base_result);

    return 0;
}
