package dev.agentgateway.identity;

import java.util.Collection;
import java.util.Set;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * A validated caller. Holds the {@link CallerIdentity} and the realm roles from
 * {@code realm_access.roles} (also exposed as {@code ROLE_<role>} authorities). The bearer token
 * itself is deliberately not kept: {@link #getCredentials()} is {@code null}, so nothing downstream
 * of authentication (sessions, logs, forwarding) can leak or replay it.
 */
public final class CallerAuthentication extends AbstractAuthenticationToken {
    private final CallerIdentity caller;
    private final Set<String> realmRoles;

    public CallerAuthentication(CallerIdentity caller, Collection<String> realmRoles) {
        super(realmRoles.stream().map(r -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + r)).toList());
        this.caller = caller;
        this.realmRoles = Set.copyOf(realmRoles);
        setAuthenticated(true);
    }

    public CallerIdentity caller() {
        return caller;
    }

    public Set<String> realmRoles() {
        return realmRoles;
    }

    @Override
    public CallerIdentity getPrincipal() {
        return caller;
    }

    @Override
    public Object getCredentials() {
        return null;
    }
}
