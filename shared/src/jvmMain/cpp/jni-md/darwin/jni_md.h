/* Minimal jni_md.h for cross-compiling the Desktop JNI wrapper.
 * The build copies the JDK's jni.h next to the target platform's
 * jni_md.h (jni.h includes "jni_md.h" from its own directory first),
 * so a Linux JDK can cross-compile the Windows/macOS natives with
 * the correct JNIEXPORT/JNICALL definitions. Definitions follow the
 * standard JDK platform headers. */
#ifndef _JAVASOFT_JNI_MD_H_
#define _JAVASOFT_JNI_MD_H_
#define JNIEXPORT __attribute__((visibility("default")))
#define JNIIMPORT __attribute__((visibility("default")))
#define JNICALL
typedef int jint;
typedef long long jlong;
typedef signed char jbyte;
#endif
