package io.cloudtrust.keycloak.authentication;

import io.cloudtrust.keycloak.Events;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.credential.CredentialModel;
import org.keycloak.events.Details;
import org.keycloak.events.EventBuilder;
import org.keycloak.events.EventType;
import org.keycloak.models.Constants;
import org.keycloak.models.SubjectCredentialManager;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.util.Arrays;
import java.util.List;

class CredentialRenewalHelperTest {
    private static final String TYPE = "ctotp";
    private static final String OLD_CRED_ID = "11111111-1111-1111-1111-111111111111";
    private static final String NEW_CRED_ID = "22222222-2222-2222-2222-222222222222";

    private AuthenticationSessionModel authSession;
    private UserModel user;
    private SubjectCredentialManager credManager;
    private EventBuilder event;
    private EventBuilder deletedEvent;
    private EventBuilder renewedEvent;
    private RequiredActionContext context;

    @BeforeEach
    void setup() {
        authSession = Mockito.mock(AuthenticationSessionModel.class);
        user = Mockito.mock(UserModel.class);
        credManager = Mockito.mock(SubjectCredentialManager.class);
        Mockito.when(user.getId()).thenReturn("user-id");
        Mockito.when(user.getUsername()).thenReturn("username");
        Mockito.when(user.credentialManager()).thenReturn(credManager);

        // First clone is the CREDENTIAL_DELETED event, second one is the CREDENTIAL_RENEWED event
        event = Mockito.mock(EventBuilder.class);
        deletedEvent = Mockito.mock(EventBuilder.class, Mockito.RETURNS_SELF);
        renewedEvent = Mockito.mock(EventBuilder.class, Mockito.RETURNS_SELF);
        Mockito.when(event.clone()).thenReturn(deletedEvent, renewedEvent);

        context = Mockito.mock(RequiredActionContext.class);
        Mockito.when(context.getAuthenticationSession()).thenReturn(authSession);
        Mockito.when(context.getUser()).thenReturn(user);
        Mockito.when(context.getEvent()).thenReturn(event);
    }

    private void givenParameter(String value) {
        Mockito.when(authSession.getClientNote(Constants.KC_ACTION_PARAMETER)).thenReturn(value);
    }

    private CredentialModel givenCredential(String id, String type, String label) {
        CredentialModel cred = new CredentialModel();
        cred.setId(id);
        cred.setType(type);
        cred.setUserLabel(label);
        Mockito.when(credManager.getStoredCredentialById(id)).thenReturn(cred);
        return cred;
    }

    private void assertNothingDone() {
        Mockito.verify(credManager, Mockito.never()).removeStoredCredentialById(Mockito.anyString());
        Mockito.verify(credManager, Mockito.never()).moveStoredCredentialTo(Mockito.anyString(), Mockito.any());
        Mockito.verify(event, Mockito.never()).clone();
    }

    /**
     * Renews OLD_CRED_ID with NEW_CRED_ID, the user's stored credentials having the given ids in priority order
     */
    private void renewWithCredentialOrder(String... orderedIds) {
        givenParameter(OLD_CRED_ID);
        givenCredential(OLD_CRED_ID, TYPE, "old label");
        givenCredential(NEW_CRED_ID, TYPE, "new label");
        List<CredentialModel> ordered = Arrays.stream(orderedIds).map(id -> {
            CredentialModel cred = new CredentialModel();
            cred.setId(id);
            return cred;
        }).toList();
        Mockito.when(credManager.getStoredCredentialsStream()).thenAnswer(i -> ordered.stream());

        CredentialRenewalHelper.completeRenewal(context, NEW_CRED_ID, TYPE);

        // The credential is moved before the old one is deleted
        InOrder inOrder = Mockito.inOrder(credManager);
        inOrder.verify(credManager).moveStoredCredentialTo(Mockito.eq(NEW_CRED_ID), Mockito.any());
        inOrder.verify(credManager).removeStoredCredentialById(OLD_CRED_ID);
    }

    @Test
    void completeRenewalKeepsFirstPositionWhenNewCredentialWasAddedLast() {
        // FIDO2 / asymmetric: new credential appended last by Keycloak
        renewWithCredentialOrder(OLD_CRED_ID, "a", "b", NEW_CRED_ID);
        Mockito.verify(credManager).moveStoredCredentialTo(NEW_CRED_ID, null);
    }

    @Test
    void completeRenewalKeepsMiddlePositionWhenNewCredentialWasAddedLast() {
        renewWithCredentialOrder("a", OLD_CRED_ID, "b", NEW_CRED_ID);
        Mockito.verify(credManager).moveStoredCredentialTo(NEW_CRED_ID, "a");
    }

    @Test
    void completeRenewalKeepsMiddlePositionWhenNewCredentialWasMovedFirst() {
        // SMS / OTP push: new credential moved first at registration
        renewWithCredentialOrder(NEW_CRED_ID, "a", "b", OLD_CRED_ID, "c");
        Mockito.verify(credManager).moveStoredCredentialTo(NEW_CRED_ID, "b");
    }

    @Test
    void completeRenewalKeepsFirstPositionWhenNewCredentialWasMovedFirst() {
        renewWithCredentialOrder(NEW_CRED_ID, OLD_CRED_ID, "a");
        Mockito.verify(credManager).moveStoredCredentialTo(NEW_CRED_ID, null);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", Constants.KC_ACTION_PARAMETER_SKIP_IF_EXISTS})
    void getCredentialIdToRenewCreationMode(String parameter) {
        givenParameter(parameter);
        Assertions.assertNull(CredentialRenewalHelper.getCredentialIdToRenew(authSession));
        Assertions.assertFalse(CredentialRenewalHelper.isRenewalMode(authSession));
    }

    @Test
    void getCredentialIdToRenewNoAuthSession() {
        Assertions.assertNull(CredentialRenewalHelper.getCredentialIdToRenew(null));
    }

    @Test
    void getCredentialIdToRenewRenewalMode() {
        givenParameter(OLD_CRED_ID);
        Assertions.assertEquals(OLD_CRED_ID, CredentialRenewalHelper.getCredentialIdToRenew(authSession));
        Assertions.assertTrue(CredentialRenewalHelper.isRenewalMode(authSession));
    }

    @Test
    void findCredentialToRenew() {
        CredentialModel cred = givenCredential(OLD_CRED_ID, TYPE, "label");
        givenCredential("other-type-id", "ctsms", "label");

        Assertions.assertSame(cred, CredentialRenewalHelper.findCredentialToRenew(user, OLD_CRED_ID, TYPE));
        Assertions.assertNull(CredentialRenewalHelper.findCredentialToRenew(user, "other-type-id", TYPE));
        Assertions.assertNull(CredentialRenewalHelper.findCredentialToRenew(user, "unknown-id", TYPE));
        Assertions.assertNull(CredentialRenewalHelper.findCredentialToRenew(user, null, TYPE));
        Assertions.assertNull(CredentialRenewalHelper.findCredentialToRenew(null, OLD_CRED_ID, TYPE));
    }

    @Test
    void checkRenewalRequestCreationMode() {
        givenParameter(null);
        Assertions.assertTrue(CredentialRenewalHelper.checkRenewalRequest(context, TYPE));
        Mockito.verify(context, Mockito.never()).failure(Mockito.anyString());
    }

    @Test
    void checkRenewalRequestValid() {
        givenParameter(OLD_CRED_ID);
        givenCredential(OLD_CRED_ID, TYPE, "label");
        Assertions.assertTrue(CredentialRenewalHelper.checkRenewalRequest(context, TYPE));
        Mockito.verify(context, Mockito.never()).failure(Mockito.anyString());
    }

    @Test
    void checkRenewalRequestUnknownCredential() {
        // Credential of another user, or not existing: not returned by the user's credential manager
        givenParameter(OLD_CRED_ID);
        Assertions.assertFalse(CredentialRenewalHelper.checkRenewalRequest(context, TYPE));
        Mockito.verify(context).failure(CredentialRenewalHelper.ERROR_INVALID_CREDENTIAL_TO_RENEW);
    }

    @Test
    void checkRenewalRequestWrongType() {
        givenParameter(OLD_CRED_ID);
        givenCredential(OLD_CRED_ID, "ctsms", "label");
        Assertions.assertFalse(CredentialRenewalHelper.checkRenewalRequest(context, TYPE));
        Mockito.verify(context).failure(CredentialRenewalHelper.ERROR_INVALID_CREDENTIAL_TO_RENEW);
    }

    @Test
    void completeRenewalCreationMode() {
        givenParameter(null);
        CredentialRenewalHelper.completeRenewal(context, NEW_CRED_ID, TYPE);
        assertNothingDone();
    }

    @Test
    void completeRenewalSuccess() {
        givenParameter(OLD_CRED_ID);
        givenCredential(OLD_CRED_ID, TYPE, "old label");
        givenCredential(NEW_CRED_ID, TYPE, "new label");

        CredentialRenewalHelper.completeRenewal(context, NEW_CRED_ID, TYPE);

        Mockito.verify(credManager).removeStoredCredentialById(OLD_CRED_ID);
        Mockito.verify(credManager, Mockito.never()).removeStoredCredentialById(NEW_CRED_ID);

        Mockito.verify(deletedEvent).event(EventType.CUSTOM_REQUIRED_ACTION);
        Mockito.verify(deletedEvent).user(user);
        Mockito.verify(deletedEvent).detail(Events.CT_EVENT_TYPE, CredentialRenewalHelper.CT_EVENT_CREDENTIAL_DELETED);
        Mockito.verify(deletedEvent).detail(Events.CT_EVENT_CREDENTIAL_ID, OLD_CRED_ID);
        Mockito.verify(deletedEvent).detail(Details.CREDENTIAL_TYPE, TYPE);
        Mockito.verify(deletedEvent).detail(CredentialRenewalHelper.DETAIL_RESOURCE_PATH, "users/user-id/credentials/" + OLD_CRED_ID);
        Mockito.verify(deletedEvent).success();

        Mockito.verify(renewedEvent).event(EventType.CUSTOM_REQUIRED_ACTION);
        Mockito.verify(renewedEvent).user(user);
        Mockito.verify(renewedEvent).detail(Events.CT_EVENT_TYPE, CredentialRenewalHelper.CT_EVENT_CREDENTIAL_RENEWED);
        Mockito.verify(renewedEvent).detail(Details.USERNAME, "username");
        Mockito.verify(renewedEvent).detail(Events.CT_EVENT_CREDENTIAL_ID, NEW_CRED_ID);
        Mockito.verify(renewedEvent).detail(CredentialRenewalHelper.DETAIL_OLD_CREDENTIAL_ID, OLD_CRED_ID);
        Mockito.verify(renewedEvent).detail(Details.CREDENTIAL_TYPE, TYPE);
        Mockito.verify(renewedEvent).detail("credential_name", "new label");
        Mockito.verify(renewedEvent).success();
    }

    @Test
    void completeRenewalWithExplicitEvent() {
        givenParameter(OLD_CRED_ID);
        givenCredential(OLD_CRED_ID, TYPE, "old label");
        givenCredential(NEW_CRED_ID, TYPE, "new label");

        CredentialRenewalHelper.completeRenewal(authSession, user, event, NEW_CRED_ID, TYPE);

        Mockito.verify(credManager).removeStoredCredentialById(OLD_CRED_ID);
        Mockito.verify(deletedEvent).success();
        Mockito.verify(renewedEvent).success();
    }

    @Test
    void completeRenewalOldCredentialDeletedInTheMeantime() {
        givenParameter(OLD_CRED_ID);
        givenCredential(NEW_CRED_ID, TYPE, "new label");

        CredentialRenewalHelper.completeRenewal(context, NEW_CRED_ID, TYPE);

        assertNothingDone();
    }

    @Test
    void completeRenewalSameCredentialId() {
        givenParameter(OLD_CRED_ID);
        givenCredential(OLD_CRED_ID, TYPE, "label");

        CredentialRenewalHelper.completeRenewal(context, OLD_CRED_ID, TYPE);

        assertNothingDone();
    }
}
