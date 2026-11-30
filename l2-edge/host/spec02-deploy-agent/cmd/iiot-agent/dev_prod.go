//go:build prod

package main

// 운영 빌드 (-tags prod): --dev 실행을 거부한다 (스펙 02 §9 MUST).
const devAllowed = false
