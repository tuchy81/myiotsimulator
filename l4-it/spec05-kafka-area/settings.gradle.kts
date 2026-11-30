rootProject.name = "spec05-kafka-area"

// 스펙 00 공통 계약 라이브러리 (com.myiot:iiot-contract)
includeBuild("../../shared/spec00-contract")

include(
    "catalog-core",   // 카탈로그·ACL 모델, 차이 계산, 클러스터 조회/적용 (콘솔 API와 시험 키트가 같이 쓴다)
    "console:api",    // Kafka 콘솔 API
    "testkit",        // raw 생성기, 명령 시험 발행기, 카탈로그 검사기
)
