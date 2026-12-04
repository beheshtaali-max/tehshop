#include <jni.h>
#include <android/log.h>
#include <openvpn/client/ovpncli.hpp>

#include <atomic>
#include <array>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#define TAG "TEH-OpenVPN3"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

using namespace openvpn;
using namespace openvpn::ClientAPI;

static JavaVM *g_vm = nullptr;

static JNIEnv *getEnv(bool &attached) {
    attached = false;
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
        attached = true;
    }
    return env;
}

class TehOpenVPNClient final : public OpenVPNClient {
public:
    explicit TehOpenVPNClient(JNIEnv *env, jobject service) {
        service_ = env->NewGlobalRef(service);
        jclass cls = env->GetObjectClass(service);
        onEvent_ = env->GetMethodID(cls, "onOpenVpnEvent",
                                    "(Ljava/lang/String;Ljava/lang/String;)V");
        protect_ = env->GetMethodID(cls, "protectSocket", "(I)Z");
        addAddress_ = env->GetMethodID(cls, "addTunAddress",
                                       "(Ljava/lang/String;ILjava/lang/String;ZZ)Z");
        addRoute_ = env->GetMethodID(cls, "addTunRoute",
                                     "(Ljava/lang/String;IZ)Z");
        addDns_ = env->GetMethodID(cls, "addTunDns", "(Ljava/lang/String;)Z");
        setMtu_ = env->GetMethodID(cls, "setTunMtu", "(I)Z");
        setSession_ = env->GetMethodID(cls, "setTunSessionName",
                                       "(Ljava/lang/String;)Z");
        establish_ = env->GetMethodID(cls, "establishTun", "()I");
        env->DeleteLocalRef(cls);
    }

    ~TehOpenVPNClient() override {
        stop();
        if (worker_.joinable()) worker_.join();
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (env && service_) env->DeleteGlobalRef(service_);
        if (attached) g_vm->DetachCurrentThread();
    }

    bool start(const std::string &profile,
               const std::string &username,
               const std::string &password) {
        if (worker_.joinable()) return false;
        Config config;
        config.content = profile;
        EvalConfig result = eval_config(config);
        if (result.error) return false;

        ProvideCreds creds;
        creds.username = username;
        creds.password = password;
        if (provide_creds(creds).error) return false;

        worker_ = std::thread([this]() {
            try {
                connect();
            } catch (const std::exception &e) {
                notify("ERROR", e.what());
            } catch (...) {
                notify("ERROR", "Unknown OpenVPN error");
            }
        });
        return true;
    }

    std::array<jlong, 2> getTunStats() const {
        const InterfaceStats stats = tun_stats();
        return {
            static_cast<jlong>(stats.bytesIn),
            static_cast<jlong>(stats.bytesOut)
        };
    }

    bool socket_protect(openvpn_io::detail::socket_type socket,
                        std::string, bool) override {
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (!env || !protect_) return false;
        jboolean ok = env->CallBooleanMethod(service_, protect_,
                                              static_cast<jint>(socket));
        if (attached) g_vm->DetachCurrentThread();
        return ok == JNI_TRUE;
    }

    bool pause_on_connection_timeout() override { return false; }

    void event(const Event &ev) override {
        notify(ev.name, ev.info);
    }

    void acc_event(const AppCustomControlMessageEvent &) override {}

    void log(const LogInfo &info) override {
        (void)info;
    }

    void external_pki_cert_request(ExternalPKICertRequest &) override {}
    void external_pki_sign_request(ExternalPKISignRequest &) override {}

    bool tun_builder_new() override { return true; }
    bool tun_builder_set_layer(int) override { return true; }
    bool tun_builder_set_remote_address(const std::string &, bool) override {
        return true;
    }

    bool tun_builder_add_address(const std::string &address, int prefix,
                                 const std::string &gateway,
                                 bool ipv6, bool net30) override {
        return callAddress(address, prefix, gateway, ipv6, net30);
    }

    bool tun_builder_add_route(const std::string &address, int prefix,
                               int, bool ipv6) override {
        return callRoute(address, prefix, ipv6);
    }

    bool tun_builder_exclude_route(const std::string &, int, int, bool) override {
        return true;
    }

    bool tun_builder_reroute_gw(bool ipv4, bool ipv6, unsigned int) override {
        bool ok = true;
        if (ipv4) ok = callRoute("0.0.0.0", 0, false) && ok;
        if (ipv6) ok = callRoute("::", 0, true) && ok;
        return ok;
    }

    bool tun_builder_set_dns_options(const DnsOptions &dns) override {
        for (const auto &entry : dns.servers) {
            for (const auto &addr : entry.second.addresses) {
                if (!callString(addDns_, addr.address)) return false;
            }
        }
        return true;
    }

    bool tun_builder_set_mtu(int mtu) override {
        return callInt(setMtu_, mtu);
    }

    bool tun_builder_set_session_name(const std::string &name) override {
        return callString(setSession_, name);
    }

    bool tun_builder_set_allow_family(int, bool) override { return true; }
    bool tun_builder_set_allow_local_dns(bool) override { return true; }

    int tun_builder_establish() override {
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (!env || !establish_) return -1;
        jint fd = env->CallIntMethod(service_, establish_);
        if (attached) g_vm->DetachCurrentThread();
        return fd;
    }

    void tun_builder_teardown(bool) override {
        notify("TUN_DOWN", "");
    }

private:
    jobject service_ = nullptr;
    jmethodID onEvent_ = nullptr;
    jmethodID protect_ = nullptr;
    jmethodID addAddress_ = nullptr;
    jmethodID addRoute_ = nullptr;
    jmethodID addDns_ = nullptr;
    jmethodID setMtu_ = nullptr;
    jmethodID setSession_ = nullptr;
    jmethodID establish_ = nullptr;
    std::thread worker_;

    void notify(const std::string &name, const std::string &info) {
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (!env || !onEvent_) return;
        jstring jname = env->NewStringUTF(name.c_str());
        jstring jinfo = env->NewStringUTF(info.c_str());
        env->CallVoidMethod(service_, onEvent_, jname, jinfo);
        env->DeleteLocalRef(jname);
        env->DeleteLocalRef(jinfo);
        if (attached) g_vm->DetachCurrentThread();
    }

    bool callString(jmethodID method, const std::string &value) {
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (!env || !method) return false;
        jstring jvalue = env->NewStringUTF(value.c_str());
        jboolean ok = env->CallBooleanMethod(service_, method, jvalue);
        env->DeleteLocalRef(jvalue);
        if (attached) g_vm->DetachCurrentThread();
        return ok == JNI_TRUE;
    }

    bool callInt(jmethodID method, int value) {
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (!env || !method) return false;
        jboolean ok = env->CallBooleanMethod(service_, method, value);
        if (attached) g_vm->DetachCurrentThread();
        return ok == JNI_TRUE;
    }

    bool callRoute(const std::string &address, int prefix, bool ipv6) {
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (!env || !addRoute_) return false;
        jstring jaddress = env->NewStringUTF(address.c_str());
        jboolean ok = env->CallBooleanMethod(service_, addRoute_,
                                              jaddress, prefix,
                                              ipv6 ? JNI_TRUE : JNI_FALSE);
        env->DeleteLocalRef(jaddress);
        if (attached) g_vm->DetachCurrentThread();
        return ok == JNI_TRUE;
    }

    bool callAddress(const std::string &address, int prefix,
                     const std::string &gateway, bool ipv6, bool net30) {
        bool attached = false;
        JNIEnv *env = getEnv(attached);
        if (!env || !addAddress_) return false;
        jstring ja = env->NewStringUTF(address.c_str());
        jstring jg = env->NewStringUTF(gateway.c_str());
        jboolean ok = env->CallBooleanMethod(service_, addAddress_,
            ja, prefix, jg, ipv6 ? JNI_TRUE : JNI_FALSE,
            net30 ? JNI_TRUE : JNI_FALSE);
        env->DeleteLocalRef(ja);
        env->DeleteLocalRef(jg);
        if (attached) g_vm->DetachCurrentThread();
        return ok == JNI_TRUE;
    }
};

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jstring JNICALL
Java_pw_fullvpn_android_vpn_openvpn_OpenVPN3Native_nativeVersion(
    JNIEnv *env, jobject) {
    return env->NewStringUTF("OpenVPN 3");
}

extern "C" JNIEXPORT jlong JNICALL
Java_pw_fullvpn_android_vpn_openvpn_OpenVPN3Native_nativeCreate(
    JNIEnv *env, jobject, jobject service) {
    try {
        return reinterpret_cast<jlong>(new TehOpenVPNClient(env, service));
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_pw_fullvpn_android_vpn_openvpn_OpenVPN3Native_nativeStart(
    JNIEnv *env, jobject, jlong handle, jstring config,
    jstring username, jstring password) {
    auto *client = reinterpret_cast<TehOpenVPNClient *>(handle);
    if (!client) return JNI_FALSE;

    const char *c = env->GetStringUTFChars(config, nullptr);
    const char *u = env->GetStringUTFChars(username, nullptr);
    const char *p = env->GetStringUTFChars(password, nullptr);

    bool ok = client->start(c ? c : "", u ? u : "", p ? p : "");

    if (c) env->ReleaseStringUTFChars(config, c);
    if (u) env->ReleaseStringUTFChars(username, u);
    if (p) env->ReleaseStringUTFChars(password, p);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_pw_fullvpn_android_vpn_openvpn_OpenVPN3Native_nativeGetStats(
    JNIEnv *env, jobject, jlong handle) {
    auto *client = reinterpret_cast<TehOpenVPNClient *>(handle);
    jlong values[2] = {0, 0};

    if (client) {
        const auto stats = client->getTunStats();
        values[0] = stats[0];
        values[1] = stats[1];
    }

    jlongArray result = env->NewLongArray(2);
    if (result) {
        env->SetLongArrayRegion(result, 0, 2, values);
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_pw_fullvpn_android_vpn_openvpn_OpenVPN3Native_nativeStop(
    JNIEnv *, jobject, jlong handle) {
    auto *client = reinterpret_cast<TehOpenVPNClient *>(handle);
    if (client) client->stop();
}

extern "C" JNIEXPORT void JNICALL
Java_pw_fullvpn_android_vpn_openvpn_OpenVPN3Native_nativeDestroy(
    JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<TehOpenVPNClient *>(handle);
}
