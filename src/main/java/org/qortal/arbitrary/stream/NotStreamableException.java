package org.qortal.arbitrary.stream;

/** This resource can't be played while it downloads: it has to be built first. */
public class NotStreamableException extends Exception {

    public NotStreamableException(String reason) {
        super(reason);
    }

}
