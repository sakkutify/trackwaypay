FROM quay.io/keycloak/keycloak:26.8.2
ENV KC_DB=postgres
ENV KC_HTTP_ENABLED=true
ENV KC_PROXY_HEADERS=xforwarded
ENV JAVA_OPTS_KC_HEAP="-Xms128m -Xmx384m"
RUN /opt/keycloak/bin/kc.sh build
COPY --chown=1000:0 themes/trackwaypay /opt/keycloak/themes/trackwaypay
COPY --chown=1000:0 trackwaypay-realm.json /opt/keycloak/data/import/trackwaypay-realm.json
CMD ["start", "--optimized", "--import-realm"]
