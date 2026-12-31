rootProject.name = "hub-services"

// 스펙 00 공통 계약 라이브러리 (com.myiot:iiot-contract 1.0.0 = 계약 2.0)
includeBuild("../../shared/spec00-contract")

include(
    "hub-common",     // Kafka mTLS 클라이언트, StdRecord 코덱(Protobuf·JSON), 레지스트리 변경 이벤트, 개발용 인증 필터
    "c09-ingest",     // C09 수집: raw → std / unmapped / dlq, 미매핑 자동 재처리 (B09)
    "c11-registry",   // C11 장치 레지스트리·섀도 (B09)
    "c12-state",      // C12 장치 상태 (B09)
    "c13-registry",   // C13 자산·태그 레지스트리 (B09)
    "c14-sink",       // C14 시계열 싱크 (B09)
)
