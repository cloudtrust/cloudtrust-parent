package io.cloudtrust.keycloak.authentication;

import io.cloudtrust.keycloak.Events;
import org.apache.commons.lang3.StringUtils;
import org.jboss.logging.Logger;
import org.keycloak.authentication.RequiredActionContext;
import org.keycloak.credential.CredentialModel;
import org.keycloak.events.Details;
import org.keycloak.events.EventBuilder;
import org.keycloak.events.EventType;
import org.keycloak.models.Constants;
import org.keycloak.models.UserModel;
import org.keycloak.sessions.AuthenticationSessionModel;

import java.util.Objects;

/**
 * Renewal mode for application initiated actions (AIA) registering a credential.
 * <p>
 * When an AIA is triggered with {@code kc_action=<action>:<credentialId>}, the required action works in renewal mode:
 * the new credential is registered as usual, then the credential identified by {@code credentialId} is deleted.
 * Without parameter (or with the Keycloak reserved {@code skip_if_exists} parameter), the AIA works in creation mode.
 * <p>
 * Usage in a required action:
 * <ul>
 *     <li>{@link #checkRenewalRequest(RequiredActionContext, String)} at the beginning of {@code requiredActionChallenge}</li>
 *     <li>{@link #completeRenewal(RequiredActionContext, String, String)} once the new credential has been stored</li>
 * </ul>
 */
public final class CredentialRenewalHelper {
    private static final Logger logger = Logger.getLogger(CredentialRenewalHelper.class);

    public static final String CT_EVENT_CREDENTIAL_RENEWED = "CREDENTIAL_RENEWED";
    public static final String CT_EVENT_CREDENTIAL_DELETED = "CREDENTIAL_DELETED";
    public static final String DETAIL_OLD_CREDENTIAL_ID = "old_credential_id";
    // Same detail as the admin events of credential deletions (stored in its own column by the event storage)
    public static final String DETAIL_RESOURCE_PATH = "resource_path";
    public static final String ERROR_INVALID_CREDENTIAL_TO_RENEW = "invalidCredentialToRenew";

    private CredentialRenewalHelper() {
    }

    /**
     * @return the id of the credential to renew, or null if the AIA works in creation mode
     */
    public static String getCredentialIdToRenew(AuthenticationSessionModel authSession) {
        if (authSession == null) {
            return null;
        }
        String parameter = authSession.getClientNote(Constants.KC_ACTION_PARAMETER);
        if (StringUtils.isBlank(parameter) || Constants.KC_ACTION_PARAMETER_SKIP_IF_EXISTS.equals(parameter)) {
            return null;
        }
        return parameter;
    }

    public static boolean isRenewalMode(AuthenticationSessionModel authSession) {
        return getCredentialIdToRenew(authSession) != null;
    }

    /**
     * Finds a credential of the user that can be renewed by the current required action
     *
     * @return the credential, or null if it does not exist, does not belong to the user or is not of the accepted type
     */
    public static CredentialModel findCredentialToRenew(UserModel user, String credentialId, String acceptedType) {
        if (user == null || credentialId == null) {
            return null;
        }
        CredentialModel credential = user.credentialManager().getStoredCredentialById(credentialId);
        if (credential == null || !Objects.equals(acceptedType, credential.getType())) {
            return null;
        }
        return credential;
    }

    /**
     * Validates the renewal request before starting the registration. Must be called at the beginning of
     * requiredActionChallenge. In creation mode, this method does nothing and returns true.
     * If the credential to renew is invalid, the required action fails and false is returned: the caller must then stop
     * processing.
     */
    public static boolean checkRenewalRequest(RequiredActionContext context, String acceptedType) {
        String credentialId = getCredentialIdToRenew(context.getAuthenticationSession());
        if (credentialId == null || findCredentialToRenew(context.getUser(), credentialId, acceptedType) != null) {
            return true;
        }
        logger.warnf("Invalid credential renewal request: credential %s can't be renewed by user %s with type %s",
                credentialId, context.getUser().getId(), acceptedType);
        context.failure(ERROR_INVALID_CREDENTIAL_TO_RENEW);
        return false;
    }

    /**
     * Completes the renewal once the new credential has been stored: moves the new credential to the position of the
     * renewed one, deletes the renewed credential and emits the CREDENTIAL_DELETED and CREDENTIAL_RENEWED events.
     * In creation mode, this method does nothing.
     */
    public static void completeRenewal(RequiredActionContext context, String newCredentialId, String acceptedType) {
        completeRenewal(context.getAuthenticationSession(), context.getUser(), context.getEvent(), newCredentialId, acceptedType);
    }

    public static void completeRenewal(AuthenticationSessionModel authSession, UserModel user, EventBuilder event,
                                       String newCredentialId, String acceptedType) {
        String oldCredentialId = getCredentialIdToRenew(authSession);
        if (oldCredentialId == null) {
            return;
        }
        if (oldCredentialId.equals(newCredentialId)) {
            logger.warnf("Renewal of credential %s for user %s: new credential has the same id, nothing deleted", oldCredentialId, user.getId());
            return;
        }
        CredentialModel oldCredential = findCredentialToRenew(user, oldCredentialId, acceptedType);
        if (oldCredential == null) {
            // Checked when the AIA started: the credential has been deleted in the meantime
            logger.warnf("Renewal of credential %s for user %s: credential not found anymore, nothing deleted", oldCredentialId, user.getId());
            return;
        }
        CredentialModel newCredential = newCredentialId == null ? null : user.credentialManager().getStoredCredentialById(newCredentialId);

        if (newCredential != null) {
            moveToPositionOf(user, newCredentialId, oldCredentialId);
        }
        user.credentialManager().removeStoredCredentialById(oldCredentialId);

        event.clone()
                .event(EventType.CUSTOM_REQUIRED_ACTION)
                .user(user)
                .detail(Events.CT_EVENT_TYPE, CT_EVENT_CREDENTIAL_DELETED)
                .detail(Details.USERNAME, user.getUsername())
                .detail(Events.CT_EVENT_CREDENTIAL_ID, oldCredential.getId())
                .detail(Details.CREDENTIAL_TYPE, oldCredential.getType())
                .detail(DETAIL_RESOURCE_PATH, "users/" + user.getId() + "/credentials/" + oldCredential.getId())
                .success();

        event.clone()
                .event(EventType.CUSTOM_REQUIRED_ACTION)
                .user(user)
                .detail(Events.CT_EVENT_TYPE, CT_EVENT_CREDENTIAL_RENEWED)
                .detail(Details.USERNAME, user.getUsername())
                .detail(Events.CT_EVENT_CREDENTIAL_ID, newCredentialId)
                .detail(Details.CREDENTIAL_TYPE, newCredential != null ? newCredential.getType() : oldCredential.getType())
                .detail("credential_name", newCredential != null ? newCredential.getUserLabel() : null)
                .detail(DETAIL_OLD_CREDENTIAL_ID, oldCredential.getId())
                .success();
    }

    /**
     * Moves the new credential to the position of the renewed one, so that a renewal does not change the order of the
     * user's credentials (registration may have put the new credential first or last).
     */
    private static void moveToPositionOf(UserModel user, String newCredentialId, String oldCredentialId) {
        // Stored credentials are ordered by priority
        String previousCredentialId = null;
        for (CredentialModel credential : user.credentialManager().getStoredCredentialsStream().toList()) {
            if (credential.getId().equals(oldCredentialId)) {
                break;
            }
            if (!credential.getId().equals(newCredentialId)) {
                previousCredentialId = credential.getId();
            }
        }
        user.credentialManager().moveStoredCredentialTo(newCredentialId, previousCredentialId);
    }
}
