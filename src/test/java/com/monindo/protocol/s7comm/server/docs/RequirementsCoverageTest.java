package com.monindo.protocol.s7comm.server.docs;

import com.monindo.protocol.s7comm.docs.RequirementsCoverage;
import org.junit.jupiter.api.Test;

/** Traceability of s7comm-server (see {@link RequirementsCoverage}). */
class RequirementsCoverageTest {

    @Test
    void traceabilityIsConsistentAndTheMatrixIsCurrent() throws Exception {
        RequirementsCoverage.check();
    }
}
