FROM quay.io/keycloak/keycloak:26.8.2 AS keycloak

FROM eclipse-temurin:21-jdk AS theme-provider
WORKDIR /build
COPY --from=keycloak /opt/keycloak/lib/lib/main/ /keycloak-libs/
COPY theme-provider/ ./
RUN mkdir classes \
    && javac --release 21 -cp '/keycloak-libs/*' -d classes TrackwayPayThemeSelectorFactory.java \
    && jar --create --file trackwaypay-theme-selector.jar -C classes . META-INF/services/org.keycloak.theme.ThemeSelectorProviderFactory

FROM keycloak
ENV KC_DB=postgres
ENV KC_HTTP_ENABLED=true
ENV KC_PROXY_HEADERS=xforwarded
ENV JAVA_OPTS_KC_HEAP="-Xms128m -Xmx384m"
COPY --from=theme-provider --chown=1000:0 /build/trackwaypay-theme-selector.jar /opt/keycloak/providers/
RUN /opt/keycloak/bin/kc.sh build --spi-theme-selector--provider=trackwaypay
COPY --chown=1000:0 themes/trackwaypay /opt/keycloak/themes/trackwaypay
COPY --chown=1000:0 trackwaypay-realm.json /opt/keycloak/data/import/trackwaypay-realm.json
CMD ["start", "--optimized", "--import-realm"]
