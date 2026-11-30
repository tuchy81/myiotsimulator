//go:build !prod

package main

// 개발 빌드: --dev 를 받는다 (소프트웨어 키, 사설 CA, 평문 HTTP 레지스트리).
const devAllowed = true
