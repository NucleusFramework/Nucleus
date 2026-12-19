# The GraalVM SVM annotations and platform classes are compileOnly: they exist only in
# a native-image build, where the substitutions and C bindings are processed. A JVM
# application never loads them.
-dontwarn org.graalvm.nativeimage.**
-dontwarn org.graalvm.word.**
-dontwarn com.oracle.svm.core.**
