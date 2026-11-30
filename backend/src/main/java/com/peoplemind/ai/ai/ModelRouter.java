package com.peoplemind.ai.ai;

import org.springframework.http.HttpStatus;

/**
 * Static model routing decision. Pure function so every row of the routing table is unit-tested.
 * <ul>
 *   <li>Only data whose effective classification is PUBLIC may reach the cloud model, and only when the tenant
 *       policy for PUBLIC is LOCAL_OR_CLOUD (the database also forbids cloud for every other classification).</li>
 *   <li>Explicit CLOUD for non-PUBLIC data is a policy denial, never a silent downgrade.</li>
 *   <li>Cloud is usable only when CLOUD_ENABLED=true and an API key is configured.</li>
 * </ul>
 */
public final class ModelRouter {

    private ModelRouter() {
    }

    public enum Preference { AUTO, LOCAL, CLOUD }

    public enum Provider { LOCAL, CLOUD }

    /** Tenant policy row for one classification (model_policies). */
    public record Policy(boolean cloudAllowed, boolean cloudFallback) {
        /** Fail-closed default when no row exists: local only, no fallback. */
        public static final Policy LOCAL_ONLY = new Policy(false, false);
    }

    public record Decision(Provider provider, HttpStatus status, String errorCode, String safeMessage) {
        static Decision use(Provider p) {
            return new Decision(p, null, null, null);
        }

        static Decision deny() {
            return new Decision(null, HttpStatus.FORBIDDEN, "MODEL_POLICY_DENIED",
                    "The requested model is not allowed for this data classification");
        }

        static Decision unavailable(String message) {
            return new Decision(null, HttpStatus.SERVICE_UNAVAILABLE, "MODEL_UNAVAILABLE", message);
        }

        public boolean allowed() {
            return provider != null;
        }
    }

    public static Decision decide(Classification effective, Preference preference, Policy policy,
            boolean localAvailable, boolean cloudConfigured) {
        Classification c = effective == null ? Classification.INTERNAL : effective;
        Preference pref = preference == null ? Preference.AUTO : preference;
        Policy p = policy == null ? Policy.LOCAL_ONLY : policy;
        boolean cloudPermitted = c == Classification.PUBLIC && p.cloudAllowed();
        return switch (pref) {
            case LOCAL -> localAvailable ? Decision.use(Provider.LOCAL)
                    : Decision.unavailable("The local model is currently unavailable");
            case CLOUD -> {
                if (!cloudPermitted) {
                    yield Decision.deny();
                }
                yield cloudConfigured ? Decision.use(Provider.CLOUD)
                        : Decision.unavailable("The cloud model is not configured");
            }
            case AUTO -> {
                if (localAvailable) {
                    yield Decision.use(Provider.LOCAL);
                }
                if (cloudPermitted && p.cloudFallback() && cloudConfigured) {
                    yield Decision.use(Provider.CLOUD);
                }
                yield Decision.unavailable("The local model is currently unavailable");
            }
        };
    }
}
