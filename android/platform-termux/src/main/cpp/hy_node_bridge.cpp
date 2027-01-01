#include <jni.h>
#include <node.h>
#include <fcntl.h>
#include <unistd.h>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

namespace {
// JNI's modified UTF-8 would encode supplementary characters as surrogate pairs.
std::string utf8(JNIEnv* env, jstring value) {
    const auto length = env->GetStringLength(value);
    const auto* chars = env->GetStringChars(value, nullptr);
    if (!chars) return {};
    std::string result;
    for (jsize i = 0; i < length; ++i) {
        unsigned c = chars[i];
        if (c >= 0xd800 && c <= 0xdbff && i + 1 < length &&
            chars[i + 1] >= 0xdc00 && chars[i + 1] <= 0xdfff) {
            c = 0x10000 + ((c - 0xd800) << 10) + (chars[++i] - 0xdc00);
        } else if (c >= 0xd800 && c <= 0xdfff) {
            c = 0xfffd;
        }
        if (c < 0x80) {
            result.push_back(c);
            continue;
        }
        if (c >= 0x10000) {
            result.push_back(0xf0 | (c >> 18));
            result.push_back(0x80 | ((c >> 12) & 63));
        } else if (c >= 0x800) {
            result.push_back(0xe0 | (c >> 12));
        }
        result.push_back((c < 0x800 ? 0xc0 : 0x80) | ((c >> 6) & 63));
        result.push_back(0x80 | (c & 63));
    }
    env->ReleaseStringChars(value, chars);
    return result;
}

std::string entry(JNIEnv* env, jobjectArray array, jsize i) {
    auto value = static_cast<jstring>(env->GetObjectArrayElement(array, i));
    if (!value) return {};
    auto text = utf8(env, value);
    env->DeleteLocalRef(value);
    return text;
}

bool redirect(const std::string& path, int target) {
    int fd = open(path.c_str(), O_WRONLY | O_TRUNC | O_NOFOLLOW);
    if (fd < 0) return false;
    if (fd == target) return true;
    bool success = dup2(fd, target) >= 0;
    close(fd);
    return success;
}
} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_huayu_agent_platform_exec_HyNodeNative_runNode(
    JNIEnv* env, jclass, jobjectArray args, jstring cwd, jobjectArray envEntries,
    jstring stdoutPath, jstring stderrPath) {
    // Process-global changes are confined to the one-shot :hy_node service.
    auto err = utf8(env, stderrPath);
    if (env->ExceptionCheck() || !redirect(err, STDERR_FILENO)) return 126;
    auto out = utf8(env, stdoutPath);
    if (env->ExceptionCheck() || !redirect(out, STDOUT_FILENO)) {
        perror("redirect stdout");
        return 126;
    }
    auto dir = utf8(env, cwd);
    if (env->ExceptionCheck() || chdir(dir.c_str()) != 0) {
        perror("chdir");
        return 126;
    }
    const auto count = env->GetArrayLength(envEntries);
    for (jsize i = 0; i < count; ++i) {
        auto pair = entry(env, envEntries, i);
        auto split = pair.find('=');
        if (env->ExceptionCheck() || split == std::string::npos) return 126;
        pair[split] = '\0';
        if (setenv(pair.c_str(), pair.c_str() + split + 1, 1) != 0) {
            perror("setenv");
            return 126;
        }
    }
    // libuv may rewrite the process title in place. Finalize storage before
    // taking pointers so even a reallocation cannot invalidate argv.
    const auto argc = env->GetArrayLength(args);
    std::vector<char> storage;
    std::vector<size_t> offsets;
    for (jsize i = 0; i < argc; ++i) {
        auto arg = entry(env, args, i);
        if (env->ExceptionCheck()) return 126;
        offsets.push_back(storage.size());
        storage.insert(storage.end(), arg.begin(), arg.end());
        storage.push_back('\0');
    }
    std::vector<char*> argv;
    for (auto offset : offsets) argv.push_back(storage.data() + offset);
    argv.push_back(nullptr);
    int code = node::Start(argc, argv.data());
    int outStatus = fflush(stdout);
    int errStatus = fflush(stderr);
    return outStatus == 0 && errStatus == 0 ? code : 126;
}
