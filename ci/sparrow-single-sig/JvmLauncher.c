#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>
int main(int argc, char **argv) {
    if(argc < 4) return 2;
    void *lib=dlopen(argv[1], RTLD_NOW|RTLD_GLOBAL);
    if(!lib){fprintf(stderr,"%s\n",dlerror());return 2;}
    jint (*create)(JavaVM **,void **,void *)=dlsym(lib,"JNI_CreateJavaVM");
    JavaVM *vm;JNIEnv *env;
    JavaVMOption options[5]={{argv[2],NULL},{"--add-modules=com.sparrowwallet.drongo,com.sparrowwallet.sparrow",NULL},{"-Djava.awt.headless=true",NULL},{"--add-reads=com.sparrowwallet.merged.module=co.nstant.in.cbor,ALL-UNNAMED",NULL},{"--enable-native-access=ALL-UNNAMED,com.sparrowwallet.drongo",NULL}};
    JavaVMInitArgs args={JNI_VERSION_1_8,5,options,JNI_FALSE};
    if(!create || create(&vm,(void **)&env,&args)!=JNI_OK) return 2;
    jclass cls=(*env)->FindClass(env,argv[3]);
    jmethodID mainMethod=cls ? (*env)->GetStaticMethodID(env,cls,"main","([Ljava/lang/String;)V") : NULL;
    if(!mainMethod){(*env)->ExceptionDescribe(env);return 2;}
    jclass stringClass=(*env)->FindClass(env,"java/lang/String");
    jobjectArray params=(*env)->NewObjectArray(env,argc-4,stringClass,NULL);
    for(int i=4;i<argc;i++)(*env)->SetObjectArrayElement(env,params,i-4,(*env)->NewStringUTF(env,argv[i]));
    (*env)->CallStaticVoidMethod(env,cls,mainMethod,params);
    int failed=(*env)->ExceptionCheck(env);
    if(failed)(*env)->ExceptionDescribe(env);
    (*vm)->DestroyJavaVM(vm);return failed ? 1 : 0;
}
