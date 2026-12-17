// SPDX-License-Identifier: MPL-2.0
/*
 * phost for the app: uvpn's rules a provider's host holds it to
 * (uvpn's docs/PROVIDER.md), behind io.uvpn.android.Phost.
 *
 * The app runs one provider, so this holds one struct ph_host.  Every call
 * comes from the main thread, which is the lock phost asks of a platform.
 * Texts cross as UTF-8 bytes both ways: what phost passes on from the
 * provider is cleaned to one line but not checked as UTF-8, which the
 * Kotlin side's decoding replaces where it is not.
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "phost.h"

static struct ph_host g_host;

/* @a as a NUL-ended C string; NULL for null, or out of memory */
static char *bytes(JNIEnv *env, jbyteArray a, size_t *len)
{
	if (!a)
		return NULL;
	jsize n = (*env)->GetArrayLength(env, a);
	char *s = malloc((size_t)n + 1);
	if (!s)
		return NULL;
	(*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)s);
	s[n] = '\0';
	if (len)
		*len = (size_t)n;
	return s;
}

static jbyteArray array(JNIEnv *env, const char *s, size_t n)
{
	jbyteArray a = (*env)->NewByteArray(env, (jsize)n);
	if (a && n)
		(*env)->SetByteArrayRegion(env, a, 0, (jsize)n, (const jbyte *)s);
	return a;
}

/* An output's text; empty if it did not fit (a buffer under phost's
 * PH_*_MAX, a bug), as phost says to send nothing then */
static jbyteArray out_array(JNIEnv *env, const struct ph_out *o)
{
	return array(env, o->failed ? "" : o->p, o->failed ? 0 : o->len);
}

/* phost names the state and the owner from tables: out of range is none */
static struct ph_tunnel tunnel(jint state, jint owner, jboolean starting)
{
	struct ph_tunnel t = {
		.state = state >= PH_DOWN && state <= PH_UP ?
				 (enum ph_state)state :
				 PH_DOWN,
		.owner = owner >= PH_NOBODY && owner <= PH_OTHER ?
				 (enum ph_owner)owner :
				 PH_NOBODY,
		.starting = starting ? 1 : 0,
	};
	return t;
}

/* A Phost.Reply of @r; NULL, with the exception pending, if any part of
 * it could not be made */
static jobject reply(JNIEnv *env, const struct ph_reply *r)
{
	jobject obj = NULL;
	jclass cls = (*env)->FindClass(env, "io/uvpn/android/Phost$Reply");
	jmethodID ctor =
		cls ? (*env)->GetMethodID(env, cls, "<init>", "([B[BI[B[B)V") :
		      NULL;
	jbyteArray text = NULL, event = NULL, profile = NULL, log = NULL;
	if (!ctor)
		goto out;
	text = out_array(env, &r->text);
	if (!text)
		goto out;
	event = out_array(env, &r->event);
	if (!event)
		goto out;
	if (r->profile) {
		profile = array(env, r->profile, r->profile_len);
		if (!profile)
			goto out;
	}
	log = array(env, r->log, strlen(r->log));
	if (!log)
		goto out;
	obj = (*env)->NewObject(env, cls, ctor, text, event, (jint)r->action,
				profile, log);
out:
	return obj;
}

JNIEXPORT void JNICALL Java_io_uvpn_android_Phost_init(JNIEnv *env,
						       jobject obj)
{
	(void)env;
	(void)obj;
	ph_init(&g_host);
}

JNIEXPORT jobject JNICALL Java_io_uvpn_android_Phost_request(
	JNIEnv *env, jobject obj, jbyteArray msg, jint state, jint owner,
	jboolean starting, jbyteArray profile_error, jlong now)
{
	(void)obj;
	struct ph_tunnel t = tunnel(state, owner, starting);
	struct ph_reply r;
	size_t len = 0;
	char *m = bytes(env, msg, &len);
	char *why = bytes(env, profile_error, NULL);
	if (!m || (profile_error && !why)) {
		free(m);
		free(why);
		return NULL;
	}
	ph_request(&g_host, m, len, &t, why, (uint64_t)now, &r);
	/* r.profile points into m: copied out before m goes */
	jobject ret = reply(env, &r);
	free(m);
	free(why);
	return ret;
}

JNIEXPORT jobject JNICALL Java_io_uvpn_android_Phost_press(
	JNIEnv *env, jobject obj, jbyteArray action, jint state, jint owner,
	jboolean starting, jlong now)
{
	(void)obj;
	struct ph_tunnel t = tunnel(state, owner, starting);
	struct ph_reply r;
	char *a = bytes(env, action, NULL);
	if (!a)
		return NULL;
	ph_press(&g_host, a, &t, (uint64_t)now, &r);
	free(a);
	return reply(env, &r);
}

JNIEXPORT jbyteArray JNICALL Java_io_uvpn_android_Phost_tunnelFailed(
	JNIEnv *env, jobject obj, jint state, jint owner, jboolean starting,
	jbyteArray why)
{
	(void)obj;
	struct ph_tunnel t = tunnel(state, owner, starting);
	char buf[PH_MSG_MAX];
	struct ph_out ev;
	char *w = bytes(env, why, NULL);
	if (!w)
		return NULL;
	ph_out_init(&ev, buf, sizeof(buf));
	ph_tunnel_failed(&g_host, &t, w, &ev);
	free(w);
	return out_array(env, &ev);
}

JNIEXPORT void JNICALL Java_io_uvpn_android_Phost_tunnelUp(JNIEnv *env,
							   jobject obj)
{
	(void)env;
	(void)obj;
	ph_tunnel_up(&g_host);
}

/* Two messages for the provider: an event and a reply, each maybe empty;
 * NULL, with the exception pending, if they could not be made */
JNIEXPORT jobjectArray JNICALL Java_io_uvpn_android_Phost_tickTexts(JNIEnv *env,
							       jobject obj,
							       jlong now)
{
	(void)obj;
	char ev_buf[PH_MSG_MAX], rep_buf[PH_MSG_MAX];
	struct ph_out ev, rep;
	jobjectArray ret = NULL;
	ph_out_init(&ev, ev_buf, sizeof(ev_buf));
	ph_out_init(&rep, rep_buf, sizeof(rep_buf));
	ph_tick(&g_host, (uint64_t)now, &ev, &rep);
	jclass cls = (*env)->FindClass(env, "[B");
	jbyteArray e = cls ? out_array(env, &ev) : NULL;
	jbyteArray r = e ? out_array(env, &rep) : NULL;
	if (r)
		ret = (*env)->NewObjectArray(env, 2, cls, NULL);
	if (ret) {
		(*env)->SetObjectArrayElement(env, ret, 0, e);
		(*env)->SetObjectArrayElement(env, ret, 1, r);
	}
	return ret;
}

JNIEXPORT jbyteArray JNICALL Java_io_uvpn_android_Phost_eventTunnel(
	JNIEnv *env, jobject obj, jint state, jint owner, jboolean starting)
{
	(void)obj;
	struct ph_tunnel t = tunnel(state, owner, starting);
	char buf[PH_MSG_MAX];
	struct ph_out ev;
	ph_out_init(&ev, buf, sizeof(buf));
	ph_event_tunnel(&t, &ev);
	return out_array(env, &ev);
}

JNIEXPORT jbyteArray JNICALL Java_io_uvpn_android_Phost_statusText(JNIEnv *env,
							       jobject obj,
							       jlong now)
{
	(void)obj;
	char buf[PH_STATUS_MAX];
	struct ph_out out;
	ph_out_init(&out, buf, sizeof(buf));
	ph_status(&g_host, (uint64_t)now, &out);
	return out_array(env, &out);
}
