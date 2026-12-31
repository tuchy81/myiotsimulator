plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// C14 시계열 싱크 (B09): iiot.std.* → 시계열 테이블 upsert (키 asset_id + metric_id + ts_ms). 제품 미정(O-10, I-09) → PostgreSQL
dependencies {
    implementation(project(":hub-common"))
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("com.h2database:h2")   // 같은 JDBC 코드를 H2(MERGE 방언)로 시험한다. PostgreSQL 방언은 스모크 시험에서 확인
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
