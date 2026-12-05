package com.travel.workers;

/** The risk check turned a booking away before payment. Lambda reports this class name as the Step Functions error. */
public class RiskRejectedException extends RuntimeException {
    public RiskRejectedException(String reasons) {
        super(reasons);
    }
}
