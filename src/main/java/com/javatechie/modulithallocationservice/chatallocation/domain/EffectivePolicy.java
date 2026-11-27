package com.javatechie.modulithallocationservice.chatallocation.domain;

/**
 * The allocation settings that apply to one inbox after the inbox policy has been laid over the tenant policy. A null
 * field means neither level sets it, so the system default applies.
 */
public record EffectivePolicy(String strategy, Boolean queueEnabled, Boolean skillRoutingEnabled) {

    public static final EffectivePolicy NONE = new EffectivePolicy(null, null, null);

    /** This policy with every setting that {@code top} defines replaced by top's value. */
    public EffectivePolicy overriddenBy(EffectivePolicy top) {
        return new EffectivePolicy(
                top.strategy != null ? top.strategy : strategy,
                top.queueEnabled != null ? top.queueEnabled : queueEnabled,
                top.skillRoutingEnabled != null ? top.skillRoutingEnabled : skillRoutingEnabled);
    }

    public boolean skillRouting() {
        return Boolean.TRUE.equals(skillRoutingEnabled);
    }
}
