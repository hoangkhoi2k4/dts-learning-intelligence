package com.dts.dts_learning_intelligence.execution;

import java.util.Objects;
import java.util.UUID;

/** A trusted adapter confirms learner capability and obtains scoped backend credentials. */
public interface TheoryExecutionAccess {
    Grant authorize(UUID learner,String requestedLicense,String learnerAuthorization);

    final class Grant {
        private final UUID learner;
        private final String license;
        private final String catalogToken;
        private final String startToken;

        public Grant(UUID learner,String license,String catalogToken,String startToken) {
            this.learner=Objects.requireNonNull(learner);
            this.license=Objects.requireNonNull(license);
            this.catalogToken=Objects.requireNonNull(catalogToken);
            this.startToken=Objects.requireNonNull(startToken);
            if (!catalogToken.matches("[A-Za-z0-9._~-]{1,8192}")
                    || !startToken.matches("[A-Za-z0-9._~-]{1,8192}")) {
                throw new IllegalArgumentException("Invalid Practice service credential");
            }
        }

        UUID learner() { return learner; }
        String license() { return license; }
        String catalogToken() { return catalogToken; }
        String startToken() { return startToken; }
    }
}
