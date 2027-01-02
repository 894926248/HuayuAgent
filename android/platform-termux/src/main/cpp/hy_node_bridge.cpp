#include <jni.h>
#include <node.h>
#include <android/log.h>
#include <cerrno>
#include <fcntl.h>
#include <sys/stat.h>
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

void recordExit(const std::string& path, int code) {
    char text[4];
    const int length = snprintf(text, sizeof(text), "%u", static_cast<unsigned>(code) & 255u);
    const int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd < 0) {
        perror("create Node status");
        return;
    }
    const ssize_t written = TEMP_FAILURE_RETRY(write(fd, text, length));
    if (close(fd) != 0 || written != length) {
        unlink(path.c_str());
        fputs("Cannot write Node status\n", stderr);
    }
}

// Bionic has no on_exit(status, ...). Install the callback on the actual Node
// environment before running its default CLI entry point (including ESM).
int runCli(const node::InitializationResult& init, const std::string& statusPath) {
    std::vector<std::string> errors;
    auto setup = node::CommonEnvironmentSetup::Create(
        init.platform(), &errors, init.args(), init.exec_args());
    for (const auto& error : errors) fprintf(stderr, "%s\n", error.c_str());
    if (!setup) return 126;
    auto* isolate = setup->isolate();
    v8::Locker locker(isolate);
    v8::Isolate::Scope isolateScope(isolate);
    v8::HandleScope handles(isolate);
    v8::Context::Scope contextScope(setup->context());
    auto* env = setup->env();
    node::SetProcessExitHandler(env, [&statusPath](node::Environment* current, int code) {
        fflush(stdout);
        fflush(stderr);
        recordExit(statusPath, code);
        const auto bytes = [](int fd) -> long long {
            struct stat info;
            return fstat(fd, &info) == 0 ? info.st_size : -1;
        };
        __android_log_print(ANDROID_LOG_INFO, "HyNodeBridge",
                            "process.exit status=%d stdoutBytes=%lld stderrBytes=%lld",
                            code, bytes(STDOUT_FILENO), bytes(STDERR_FILENO));
        node::DefaultProcessExitHandler(current, code);
    });
    if (node::LoadEnvironment(env, node::StartExecutionCallback{}).IsEmpty()) return 1;
    return node::SpinEventLoop(env).FromMaybe(1);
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
    if (setvbuf(stdout, nullptr, _IONBF, 0) != 0 || setvbuf(stderr, nullptr, _IONBF, 0) != 0) {
        fputs("Cannot disable Node stdio buffering\n", stderr);
        return 126;
    }
    const auto statusPath = out + ".exit";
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
    const auto argc = env->GetArrayLength(args);
    std::vector<std::string> argv;
    for (jsize i = 0; i < argc; ++i) {
        argv.push_back(entry(env, args, i));
        if (env->ExceptionCheck()) return 126;
    }
    __android_log_print(ANDROID_LOG_INFO, "HyNodeBridge", "starting Node");
    auto init = node::InitializeOncePerProcess(argv);
    for (const auto& error : init->errors()) fprintf(stderr, "%s\n", error.c_str());
    int code = init->early_return() ? init->exit_code() : runCli(*init, statusPath);
    node::TearDownOncePerProcess();
    int outStatus = fflush(stdout);
    int errStatus = fflush(stderr);
    if (outStatus != 0 || errStatus != 0) code = 126;
    recordExit(statusPath, code);
    __android_log_print(ANDROID_LOG_INFO, "HyNodeBridge", "returned status=%d", code);
    return code;
}
