// SPDX-License-Identifier: MPL-2.0
/*
 * uvpn-android — JNI bridge between UvpnNative (Kotlin) and the uvpn core
 *
 * Owns the embedding contract from the native side:
 *
 *   start(configPath)  spawn a thread running uvpn_main() in managed-tun
 *                      mode: userspace-only libdco, deferred tun
 *                      (ldco_userspace_defer_tun()), platform_ops and the
 *                      log sink wired to Java callbacks
 *   stop()             uvpn_request_stop() — the loop exits cleanly,
 *                      sessions send the EXIT notify, callbacks stop
 *   attachTunFd(fd)    ldco_userspace_attach_tun_fd() — called by the
 *                      service with VpnService.establish().detachFd()
 *   checkConfig(path)  uvpn_check_config(): validate a config as a start
 *                      would, without starting anything (any thread)
 *
 * Callbacks up into UvpnNative (all static methods):
 *   onLog(line)            every log line (also mirrored to logcat)
 *   onSocketCreated(fd)    a transport socket was created — the service
 *                          MUST VpnService.protect() it
 *   onCommit(set)          the network settings now, whole, in their text
 *                          form; the service establishes the device for
 *                          them and attaches it, 0 or -1 back to the core
 *   onPeerStatus(lines)    every peer, every few seconds
 *   onAuthPending(...)     off-band authentication requested
 *   onStopped()            uvpn_main() returned
 *
 * Callbacks fire on the uvpn thread (attached to the JVM for its
 * lifetime); the Kotlin side is responsible for any marshalling.
 *
 * Copyright (C) 2026 Clavenza Srl
 * Author: Antonio Quartulli <antonio@clavenza.it>
 */

#include <errno.h>
#include <inttypes.h>
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <android/log.h>

#include "libdco.h"

#include "log.h"
#include "netset.h"
#include "platform.h"

#define LOG_TAG "uvpn"
#define CHECK_OUT_LEN 32768 /* a config check's messages */
#define SET_LEN (128 * 1024) /* a set's text form, at its largest */

int uvpn_main(int argc, char **argv);
void uvpn_request_stop(void);
void uvpn_request_reload(void);
void uvpn_submit_cr_response(const char *text);
int uvpn_check_config(const char *path, char *out, size_t outlen);

static JavaVM *g_vm;
static jclass g_cls; /* io.uvpn.android.UvpnNative (global ref) */
static jmethodID g_on_log, g_on_socket, g_on_commit, g_on_peer_status,
	g_on_auth_pending, g_on_stopped;

static pthread_t g_thread;
static int g_running;
static char *g_config_path;

/* Get a JNIEnv for the current thread, attaching it if needed (the uvpn
 * thread attaches once at start and detaches at exit).
 */
static JNIEnv *jni_env(void)
{
	JNIEnv *env = NULL;

	if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK)
		return env;
	if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) {
		__android_log_write(ANDROID_LOG_ERROR, LOG_TAG,
				    "jni: cannot attach thread to the JVM");
		return NULL;
	}
	return env;
}

/* Defence in depth: the Kotlin callbacks catch everything, but a pending
 * Java exception left on this thread would make the next JNI call abort
 * the process.  Log and clear it after every call into Java.
 */
static void jni_check(JNIEnv *env, const char *what)
{
	if (!(*env)->ExceptionCheck(env))
		return;
	__android_log_print(ANDROID_LOG_ERROR, LOG_TAG,
			    "jni: Java exception in %s", what);
	(*env)->ExceptionDescribe(env);
	(*env)->ExceptionClear(env);
}

/* Length of the valid UTF-8 sequence at @s that is also valid modified
 * UTF-8 for NewStringUTF (1-3 bytes, no overlongs, no surrogates), 4 for
 * a valid supplementary-plane sequence (which modified UTF-8 cannot carry
 * as-is), or 0 if the bytes at @s are not valid UTF-8.
 */
static size_t utf8_seq_len(const unsigned char *s)
{
	if (s[0] < 0x80)
		return 1;
	if (s[0] >= 0xc2 && s[0] <= 0xdf)
		return (s[1] & 0xc0) == 0x80 ? 2 : 0;
	if (s[0] >= 0xe0 && s[0] <= 0xef) {
		if ((s[1] & 0xc0) != 0x80 || (s[2] & 0xc0) != 0x80)
			return 0;
		if (s[0] == 0xe0 && s[1] < 0xa0)
			return 0; /* overlong */
		if (s[0] == 0xed && s[1] >= 0xa0)
			return 0; /* UTF-16 surrogate */
		return 3;
	}
	if (s[0] >= 0xf0 && s[0] <= 0xf4) {
		if ((s[1] & 0xc0) != 0x80 || (s[2] & 0xc0) != 0x80 ||
		    (s[3] & 0xc0) != 0x80)
			return 0;
		if ((s[0] == 0xf0 && s[1] < 0x90) ||
		    (s[0] == 0xf4 && s[1] >= 0x90))
			return 0; /* overlong / beyond U+10FFFF */
		return 4;
	}
	return 0;
}

/* NewStringUTF() requires valid modified UTF-8 and aborts (CheckJNI) or
 * misbehaves on anything else, yet log lines and pushed strings can carry
 * arbitrary bytes from the peer.  Every string handed to Java goes through
 * here: invalid bytes become '?', supplementary-plane characters U+FFFD.
 * The result never grows, so a copy of the input size suffices.
 */
static jstring new_jstring(JNIEnv *env, const char *in)
{
	if (!in)
		in = "";

	size_t len = strlen(in);
	char *out = malloc(len + 1);

	if (!out)
		return NULL;

	const unsigned char *s = (const unsigned char *)in;
	size_t o = 0;

	while (*s) {
		size_t n = utf8_seq_len(s);

		if (n == 0) {
			out[o++] = '?';
			s++;
		} else if (n == 4) {
			memcpy(out + o, "\xef\xbf\xbd", 3); /* U+FFFD */
			o += 3;
			s += 4;
		} else {
			memcpy(out + o, s, n);
			o += n;
			s += n;
		}
	}
	out[o] = '\0';

	jstring js = (*env)->NewStringUTF(env, out);

	free(out);
	jni_check(env, "NewStringUTF");
	return js;
}

/* ------------------------------------------------------------------ */
/* uvpn -> Java callbacks                                               */
/* ------------------------------------------------------------------ */

static void cb_log(const char *line, void *user_data)
{
	(void)user_data;
	__android_log_write(ANDROID_LOG_INFO, LOG_TAG, line);

	JNIEnv *env = jni_env();

	if (!env)
		return;

	jstring jline = new_jstring(env, line);

	if (jline) {
		(*env)->CallStaticVoidMethod(env, g_cls, g_on_log, jline);
		jni_check(env, "onLog");
		(*env)->DeleteLocalRef(env, jline);
	}
}

static void cb_socket_created(int fd)
{
	JNIEnv *env = jni_env();

	if (!env)
		return;
	(*env)->CallStaticVoidMethod(env, g_cls, g_on_socket, (jint)fd);
	jni_check(env, "onSocketCreated");
}

/* The settings, whole: their text form, applied by the service on this
 * thread.  It establishes the device and attaches its fd before returning,
 * so the fd swap cannot race the tun I/O, which runs on this thread too.
 */
static int cb_commit(const struct netset *s)
{
	JNIEnv *env = jni_env();
	char *buf = malloc(SET_LEN);
	jstring jset;
	jint ret = -1;

	if (!env || !buf || netset_format(s, buf, SET_LEN) < 0) {
		free(buf);
		return -1;
	}
	jset = new_jstring(env, buf);
	free(buf);
	if (jset) {
		ret = (*env)->CallStaticIntMethod(env, g_cls, g_on_commit, jset);
		if ((*env)->ExceptionCheck(env))
			ret = -1;
		jni_check(env, "onCommit");
		(*env)->DeleteLocalRef(env, jset);
	}
	return ret ? -1 : 0;
}

static size_t len_of(const char *s)
{
	return s ? strlen(s) : 0;
}

/* The peers, one line each, tab-separated: name, remote, proto, state
 * (0 down, 1 connecting, 2 up), server, redirect4, redirect6, uptime,
 * retry, rx_bytes, tx_bytes, then the comma-separated addresses, DNS
 * servers, their domains and routes, empty when none.  Names and
 * addresses are config tokens or numeric addresses, so they carry no tabs
 * or newlines.
 */
static void cb_peer_status(const struct platform_peer *peers, int count)
{
	JNIEnv *env = jni_env();
	size_t cap = 1, len = 0;
	char *buf;

	if (!env)
		return;
	for (int i = 0; i < count; i++)
		cap += 256 + len_of(peers[i].addr) + len_of(peers[i].dns) +
		       len_of(peers[i].domains) + len_of(peers[i].routes);
	buf = malloc(cap);
	if (!buf)
		return;
	buf[0] = '\0';
	for (int i = 0; i < count; i++) {
		const struct platform_peer *p = &peers[i];
		int n = snprintf(buf + len, cap - len,
				 "%.80s\t%.80s\t%s\t%d\t%d\t%d\t%d\t%u\t%u\t%" PRIu64 "\t%" PRIu64 "\t%s\t%s\t%s\t%s\n",
				 p->name, p->remote, p->proto, (int)p->state,
				 p->server, p->redirect4, p->redirect6,
				 p->uptime_secs, p->retry_secs, p->rx_bytes,
				 p->tx_bytes, p->addr ? p->addr : "",
				 p->dns ? p->dns : "",
				 p->domains ? p->domains : "",
				 p->routes ? p->routes : "");

		if (n < 0 || (size_t)n >= cap - len) {
			buf[len] = '\0'; /* drop the cut line */
			break;
		}
		len += n;
	}

	jstring jlines = new_jstring(env, buf);

	free(buf);
	if (jlines) {
		(*env)->CallStaticVoidMethod(env, g_cls, g_on_peer_status, jlines);
		jni_check(env, "onPeerStatus");
		(*env)->DeleteLocalRef(env, jlines);
	}
}

/* Off-band auth: hand the raw INFO_PRE payload up so the app opens the URL
 * (WEB_AUTH/OPEN_URL) or prompts for a code (CR_TEXT -> UvpnNative.crResponse).
 */
static void cb_auth_pending(const char *peer, const char *extra,
			    unsigned timeout_secs)
{
	JNIEnv *env = jni_env();

	if (!env)
		return;

	jstring jpeer = new_jstring(env, peer);
	jstring jextra = new_jstring(env, extra);

	if (jpeer && jextra) {
		(*env)->CallStaticVoidMethod(env, g_cls, g_on_auth_pending,
					     jpeer, jextra, (jint)timeout_secs);
		jni_check(env, "onAuthPending");
	}
	if (jpeer)
		(*env)->DeleteLocalRef(env, jpeer);
	if (jextra)
		(*env)->DeleteLocalRef(env, jextra);
}

static const struct platform_ops jni_ops = {
	.commit = cb_commit,
	.peer_status = cb_peer_status,
	.socket_created = cb_socket_created,
	.auth_pending = cb_auth_pending,
};

/* ------------------------------------------------------------------ */
/* The uvpn thread                                                      */
/* ------------------------------------------------------------------ */

static void *uvpn_thread(void *arg)
{
	(void)arg;

	char *argv[] = { "uvpn", "--config", g_config_path, NULL };

	jni_env(); /* attach for the callbacks' lifetime */
	uvpn_main(3, argv);

	JNIEnv *env = jni_env();

	if (env) {
		(*env)->CallStaticVoidMethod(env, g_cls, g_on_stopped);
		jni_check(env, "onStopped");
		(*g_vm)->DetachCurrentThread(g_vm);
	}

	free(g_config_path);
	g_config_path = NULL;
	g_running = 0;
	return NULL;
}

/* ------------------------------------------------------------------ */
/* Java -> native entry points                                          */
/* ------------------------------------------------------------------ */

JNIEXPORT jint JNICALL Java_io_uvpn_android_UvpnNative_start(
	JNIEnv *env, jclass cls, jstring config_path)
{
	(void)cls;

	if (g_running)
		return -EBUSY;

	const char *path = (*env)->GetStringUTFChars(env, config_path, NULL);

	if (!path)
		return -EINVAL;
	g_config_path = strdup(path);
	(*env)->ReleaseStringUTFChars(env, config_path, path);

	/* Managed-tun embedding: userspace data plane, tun fd arrives later
	 * via attachTunFd(), the network settings go to the service.
	 */
	platform_set_ops(&jni_ops);
	log_set_sink(cb_log, NULL);
	setenv("LIBDCO_BACKEND", "userspace", 1);
	ldco_userspace_defer_tun();

	g_running = 1;
	if (pthread_create(&g_thread, NULL, uvpn_thread, NULL) != 0) {
		g_running = 0;
		free(g_config_path);
		g_config_path = NULL;
		return -errno;
	}
	pthread_detach(g_thread);
	return 0;
}

JNIEXPORT void JNICALL Java_io_uvpn_android_UvpnNative_stop(JNIEnv *env,
							    jclass cls)
{
	(void)env;
	(void)cls;
	uvpn_request_stop();
}

/* Ask the running engine to re-read its config file and reconcile the server
 * set (add/remove remotes) without disturbing unchanged sessions.  The
 * service rewrites uvpn.conf first.
 */
JNIEXPORT void JNICALL Java_io_uvpn_android_UvpnNative_reload(JNIEnv *env,
							      jclass cls)
{
	(void)env;
	(void)cls;
	uvpn_request_reload();
}

JNIEXPORT jint JNICALL Java_io_uvpn_android_UvpnNative_attachTunFd(
	JNIEnv *env, jclass cls, jint fd)
{
	(void)env;
	(void)cls;
	return ldco_userspace_attach_tun_fd(fd);
}

/* crtext: deliver the code the user typed; uvpn sends it as CR_RESPONSE. */
JNIEXPORT void JNICALL Java_io_uvpn_android_UvpnNative_crResponse(
	JNIEnv *env, jclass cls, jstring text)
{
	(void)cls;

	const char *s = (*env)->GetStringUTFChars(env, text, NULL);

	if (s) {
		uvpn_submit_cr_response(s);
		(*env)->ReleaseStringUTFChars(env, text, s);
	}
}

/*
 * Validate the config file @config_path without running it.  Returns the
 * verdict and the core's messages as "0\n<messages>" (valid) or
 * "1\n<messages>" (invalid); UvpnNative.checkConfig() decodes it.
 */
JNIEXPORT jstring JNICALL Java_io_uvpn_android_UvpnNative_nativeCheckConfig(
	JNIEnv *env, jclass cls, jstring config_path)
{
	(void)cls;

	const char *path = (*env)->GetStringUTFChars(env, config_path, NULL);
	char *out = malloc(CHECK_OUT_LEN + 2);
	jstring ret = NULL;

	if (path && out) {
		int rc = uvpn_check_config(path, out + 2, CHECK_OUT_LEN);

		out[0] = rc == 0 ? '0' : '1';
		out[1] = '\n';
		ret = new_jstring(env, out);
	}
	if (path)
		(*env)->ReleaseStringUTFChars(env, config_path, path);
	free(out);
	return ret;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
	(void)reserved;

	JNIEnv *env = NULL;

	g_vm = vm;
	if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
		return JNI_ERR;

	jclass cls = (*env)->FindClass(env, "io/uvpn/android/UvpnNative");

	if (!cls)
		return JNI_ERR;
	g_cls = (*env)->NewGlobalRef(env, cls);

	g_on_log = (*env)->GetStaticMethodID(env, g_cls, "onLog",
					     "(Ljava/lang/String;)V");
	g_on_socket = (*env)->GetStaticMethodID(env, g_cls, "onSocketCreated",
						"(I)V");
	g_on_commit = (*env)->GetStaticMethodID(env, g_cls, "onCommit",
						"(Ljava/lang/String;)I");
	g_on_peer_status = (*env)->GetStaticMethodID(
		env, g_cls, "onPeerStatus", "(Ljava/lang/String;)V");
	g_on_auth_pending = (*env)->GetStaticMethodID(
		env, g_cls, "onAuthPending",
		"(Ljava/lang/String;Ljava/lang/String;I)V");
	g_on_stopped = (*env)->GetStaticMethodID(env, g_cls, "onStopped",
						 "()V");
	if (!g_on_log || !g_on_socket || !g_on_commit || !g_on_peer_status ||
	    !g_on_auth_pending || !g_on_stopped)
		return JNI_ERR;

	return JNI_VERSION_1_6;
}
