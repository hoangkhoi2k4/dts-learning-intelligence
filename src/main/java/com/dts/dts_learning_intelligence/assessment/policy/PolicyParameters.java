package com.dts.dts_learning_intelligence.assessment.policy;

/** Contract for typed policy parameters supplied by each domain module.
 * No policy activation or algorithm defaults are defined by this interface. */
public interface PolicyParameters {
    PolicyType type();
    void validate();
    enum PolicyType { ASSESSMENT, RECOMMENDATION, REVIEW, PLANNER }
    enum Domain { THEORY, SIMULATION, COMMON }
}
