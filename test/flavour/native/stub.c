// SPDX-License-Identifier: MPL-2.0
/* The stub provider's native side: the OpenSSL uvpn links, by name */
#include <jni.h>
#include <openssl/crypto.h>

JNIEXPORT jstring JNICALL Java_com_example_vpn_StubProvider_openssl(JNIEnv *env, jclass cls)
{
	(void)cls;
	return (*env)->NewStringUTF(env, OpenSSL_version(OPENSSL_VERSION));
}
