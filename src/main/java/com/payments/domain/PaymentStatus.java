package com.payments.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * Payment lifecycle states and their valid transitions.
 *
 * <pre>
 *  CREATED ──► AUTHORIZED ──► CAPTURED
 *     │             │
 *     └─────────────┴──► FAILED
 *
 *  CAPTURED ──► REFUNDED
 * </pre>
 */
public enum PaymentStatus {

    CREATED {
        @Override
        public Set<PaymentStatus> validTransitions() {
            return EnumSet.of(AUTHORIZED, FAILED);
        }
    },
    AUTHORIZED {
        @Override
        public Set<PaymentStatus> validTransitions() {
            return EnumSet.of(CAPTURED, FAILED);
        }
    },
    CAPTURED {
        @Override
        public Set<PaymentStatus> validTransitions() {
            return EnumSet.of(REFUNDED);
        }
    },
    FAILED {
        @Override
        public Set<PaymentStatus> validTransitions() {
            return EnumSet.noneOf(PaymentStatus.class);
        }
    },
    REFUNDED {
        @Override
        public Set<PaymentStatus> validTransitions() {
            return EnumSet.noneOf(PaymentStatus.class);
        }
    };

    public abstract Set<PaymentStatus> validTransitions();

    public boolean canTransitionTo(PaymentStatus next) {
        return validTransitions().contains(next);
    }

    public boolean isTerminal() {
        return validTransitions().isEmpty();
    }
}
