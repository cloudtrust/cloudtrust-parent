package io.cloudtrust.keycloak.api;

import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.RuntimeDelegate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.Config;
import org.keycloak.common.Profile;
import org.keycloak.jose.jws.JWSBuilder;
import org.keycloak.models.ClientModel;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.protocol.oidc.mappers.AdminApiAudienceMapper;
import org.keycloak.representations.AccessToken;
import org.keycloak.services.managers.AppAuthManager.BearerTokenAuthenticator;
import org.keycloak.services.managers.AuthenticationManager;
import org.keycloak.services.managers.RealmManager;
import org.keycloak.services.resources.admin.AdminAuth;
import org.mockito.Answers;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Tests of the copy of AdminRoot#authenticateRealmAdminRequest (Keycloak 26.8.2): the token must have the audience and the
 * scope of the Admin REST API, unless the check is disabled with the same option as in Keycloak
 */
class ApiResourceTest {
    private static final String REALM_NAME = "my-realm";
    private static final String CLIENT_ID = "my-client";
    private static final String AUDIENCE = "http://localhost:8080/admin/realms/my-realm";
    private static final String AUDIENCE_CHECK_OPTION = "keycloak.admin.audienceCheckEnabled";
    private static final String ADMIN_AUTH_KEY = "AdminRoot.adminAuth";

    private final MultivaluedMap<String, String> requestHeaders = new MultivaluedHashMap<>();
    private KeycloakSession session;
    private KeycloakContext context;
    private HttpHeaders headers;
    private RealmModel realm;
    private ClientModel client;
    private UserModel user;
    private AccessToken verifiedToken;
    private ApiResource resource;

    @BeforeAll
    static void initKeycloak() {
        Config.init(new Config.SystemPropertiesConfigProvider());
        Profile.defaults();
        // The JAX-RS exceptions need an implementation of RuntimeDelegate to build their response: a minimal one is enough
        var delegate = mock(RuntimeDelegate.class);
        when(delegate.createResponseBuilder()).thenAnswer(invocation -> responseBuilder());
        RuntimeDelegate.setInstance(delegate);
    }

    @AfterAll
    static void resetKeycloak() {
        RuntimeDelegate.setInstance(null);
        Profile.reset();
    }

    private static Response.ResponseBuilder responseBuilder() {
        var status = new AtomicInteger(200);
        var builder = mock(Response.ResponseBuilder.class, Answers.RETURNS_SELF);
        when(builder.status(anyInt())).thenAnswer(invocation -> {
            status.set(invocation.getArgument(0));
            return builder;
        });
        when(builder.status(any(Response.StatusType.class))).thenAnswer(invocation -> {
            status.set(invocation.<Response.StatusType>getArgument(0).getStatusCode());
            return builder;
        });
        when(builder.build()).thenAnswer(invocation -> {
            var response = mock(Response.class);
            when(response.getStatus()).thenReturn(status.get());
            when(response.getStatusInfo()).thenReturn(Response.Status.fromStatusCode(status.get()));
            return response;
        });
        return builder;
    }

    @AfterEach
    void resetOption() {
        System.clearProperty(AUDIENCE_CHECK_OPTION);
    }

    @BeforeEach
    void setUp() {
        session = mock(KeycloakSession.class);
        context = mock(KeycloakContext.class);
        when(session.getContext()).thenReturn(context);
        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);
        realm = mock(RealmModel.class);
        client = mock(ClientModel.class);
        user = mock(UserModel.class);
        when(realm.getClientByClientId(CLIENT_ID)).thenReturn(client);
        verifiedToken = new AccessToken();
        verifiedToken.setScope("openid kc-admin-api");
        resource = new ApiResource(session);
        sendBearerToken(REALM_NAME);
    }

    private void sendBearerToken(String issuerRealm) {
        var token = new AccessToken();
        token.issuer("http://localhost:8080/realms/" + issuerRealm);
        token.issuedFor(CLIENT_ID);
        requestHeaders.putSingle(HttpHeaders.AUTHORIZATION, "Bearer " + new JWSBuilder().jsonContent(token).none());
    }

    /**
     * Runs the authentication with Keycloak's classes replaced by mocks
     *
     * @param realmName    name of the realm known by the RealmManager (null: no such realm)
     * @param authenticate result of BearerTokenAuthenticator#authenticate (null: the token is refused by Keycloak)
     */
    private AdminAuth authenticate(String realmName, AuthenticationManager.AuthResult authenticate, Checks checks) {
        try (MockedConstruction<RealmManager> realms = mockConstruction(RealmManager.class,
                (mock, ctx) -> when(mock.getRealmByName(realmName)).thenReturn(realm));
             MockedConstruction<BearerTokenAuthenticator> authenticators = mockConstruction(BearerTokenAuthenticator.class,
                     withSettings().defaultAnswer(Answers.RETURNS_SELF),
                     (mock, ctx) -> when(mock.authenticate()).thenReturn(authenticate));
             MockedStatic<AdminApiAudienceMapper> mapper = mockStatic(AdminApiAudienceMapper.class)) {
            mapper.when(() -> AdminApiAudienceMapper.getAdminApiAudience(session, realm)).thenReturn(AUDIENCE);
            try {
                return resource.authenticateRealmAdminRequest(headers);
            } finally {
                if (checks != null) {
                    checks.verify(authenticators.constructed().isEmpty() ? null : authenticators.constructed().get(0));
                }
            }
        }
    }

    private interface Checks {
        void verify(BearerTokenAuthenticator authenticator);
    }

    private AuthenticationManager.AuthResult validAuthResult() {
        return new AuthenticationManager.AuthResult(user, null, verifiedToken, client);
    }

    @Test
    void tokenWithAudienceAndScopeIsAccepted() {
        var auth = authenticate(REALM_NAME, validAuthResult(), authenticator -> verify(authenticator).setAudience(AUDIENCE));

        assertSame(realm, auth.getRealm());
        assertSame(user, auth.getUser());
        assertSame(client, auth.getClient());
        assertSame(verifiedToken, auth.getToken());
        verify(context).setRealm(realm);
        verify(context).setBearerToken(verifiedToken);
        // Keycloak reads the AdminAuth of the request from the session
        verify(session).setAttribute(ADMIN_AUTH_KEY, auth);
    }

    @Test
    void realmIsGivenToTheBearerTokenAuthenticator() {
        authenticate(REALM_NAME, validAuthResult(), authenticator -> verify(authenticator).setRealm(realm));
    }

    @Test
    void tokenRefusedByKeycloakIsNotAuthorized() {
        // for instance when the audience of the token is not the one of the Admin REST API
        assertThrows(NotAuthorizedException.class, () -> authenticate(REALM_NAME, null, authenticator -> verify(authenticator).setAudience(AUDIENCE)));
        verify(session, never()).setAttribute(any(), any());
    }

    @Test
    void tokenWithoutAdminApiScopeIsNotAuthorized() {
        verifiedToken.setScope("openid profile");
        assertThrows(NotAuthorizedException.class, () -> authenticate(REALM_NAME, validAuthResult(), null));
        verify(session, never()).setAttribute(any(), any());
    }

    @Test
    void tokenWithoutAnyScopeIsNotAuthorized() {
        verifiedToken.setScope(null);
        assertThrows(NotAuthorizedException.class, () -> authenticate(REALM_NAME, validAuthResult(), null));
    }

    @Test
    void checkCanBeDisabledWithTheOptionOfKeycloak() {
        System.setProperty(AUDIENCE_CHECK_OPTION, "false");
        verifiedToken.setScope("openid");

        var auth = authenticate(REALM_NAME, validAuthResult(), authenticator -> verify(authenticator, never()).setAudience(any()));

        assertSame(user, auth.getUser());
    }

    @Test
    void missingAuthorizationHeaderIsNotAuthorized() {
        requestHeaders.clear();
        assertThrows(NotAuthorizedException.class, () -> authenticate(REALM_NAME, validAuthResult(), null));
    }

    @Test
    void unknownRealmIsNotAuthorized() {
        assertThrows(NotAuthorizedException.class, () -> authenticate("other-realm", validAuthResult(), null));
    }

    @Test
    void realmNameOfTheIssuerIsDecoded() {
        sendBearerToken("my%20realm");
        var auth = authenticate("my realm", validAuthResult(), null);
        assertSame(realm, auth.getRealm());
    }

    @Test
    void unknownClientIsNotFound() {
        // Our change: the client of the token is looked up in the realm
        when(realm.getClientByClientId(CLIENT_ID)).thenReturn(null);
        assertThrows(NotFoundException.class, () -> authenticate(REALM_NAME, validAuthResult(), null));
    }

    @Test
    void lookedUpClientIsTheOneOfTheToken() {
        var auth = authenticate(REALM_NAME, validAuthResult(), null);
        assertEquals(client, auth.getClient());
        verify(realm, Mockito.atLeastOnce()).getClientByClientId(CLIENT_ID);
    }
}
