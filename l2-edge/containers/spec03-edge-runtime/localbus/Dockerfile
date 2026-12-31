# C02 로컬 버스 (스펙 03 §4, B05 드라이버 계정, B16-7 SIGHUP 재적재). 빌드 컨텍스트는 저장소 루트다.
#   docker build -f l2-edge/containers/spec03-edge-runtime/localbus/Dockerfile -t iiot/mosquitto:dev .
FROM eclipse-mosquitto:2.0.20
COPY l2-edge/containers/spec03-edge-runtime/localbus/mosquitto.conf /mosquitto/config/mosquitto.conf
COPY l2-edge/containers/spec03-edge-runtime/localbus/acl /mosquitto/config/acl
COPY l2-edge/containers/spec03-edge-runtime/localbus/localbus-render /usr/local/bin/localbus-render
COPY l2-edge/containers/spec03-edge-runtime/localbus/entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh /usr/local/bin/localbus-render
ENTRYPOINT ["/entrypoint.sh"]
CMD ["/usr/sbin/mosquitto", "-c", "/mosquitto/config/mosquitto.conf"]
