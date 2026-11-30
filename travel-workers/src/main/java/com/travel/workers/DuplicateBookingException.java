package com.travel.workers;

/** A booking ID that another execution already claimed. Lambda reports this class name as the Step Functions error. */
public class DuplicateBookingException extends RuntimeException {
    public DuplicateBookingException(String bookingId) {
        super("Booking ID already used by another execution: " + bookingId);
    }
}
