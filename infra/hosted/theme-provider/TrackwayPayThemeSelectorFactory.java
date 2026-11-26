package io.github.sakkutify.trackwaypay.auth;

import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.theme.DefaultThemeSelectorProvider;
import org.keycloak.theme.DefaultThemeSelectorProviderFactory;
import org.keycloak.theme.Theme;
import org.keycloak.theme.ThemeSelectorProvider;

public final class TrackwayPayThemeSelectorFactory extends DefaultThemeSelectorProviderFactory {
    @Override
    public String getId() {
        return "trackwaypay";
    }

    @Override
    public ThemeSelectorProvider create(KeycloakSession session) {
        return new DefaultThemeSelectorProvider(session) {
            @Override
            public String getDefaultThemeName(Theme.Type type) {
                RealmModel realm = session.getContext().getRealm();
                if (type == Theme.Type.LOGIN && realm != null && "trackwaypay".equals(realm.getName())) {
                    return "trackwaypay";
                }
                return super.getDefaultThemeName(type);
            }
        };
    }
}
