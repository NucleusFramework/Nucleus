plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(libs.asm)
}

gradlePlugin {
    plugins {
        create("nucleusNativeModule") {
            id = "nucleus.native-module"
            implementationClass = "dev.nucleusframework.gradle.NativeModulePlugin"
        }
    }
}
