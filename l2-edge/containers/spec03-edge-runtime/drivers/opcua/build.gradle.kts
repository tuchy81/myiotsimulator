// B05 공식 드라이버 팩 opcua (Eclipse Milo, 구독형). build/driver/driver.tar.gz
plugins { `java-library` }

base { archivesName.set("iiot-driver-opcua") }

dependencies {
    compileOnly("com.myiot:iiot-collector-spi:1.0.0")
    implementation(project(":drivers:cmdarea"))
    implementation("org.eclipse.milo:sdk-client:0.6.14")
    testImplementation("com.myiot:iiot-collector-spi:1.0.0")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach { maxHeapSize = "256m" }

apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))
