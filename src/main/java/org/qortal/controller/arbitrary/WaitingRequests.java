package org.qortal.controller.arbitrary;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Limits how many requests hold a thread while they wait. If there are too many, the one that has waited
 * longest gives way: we can't see that a player has left, but the one that did is usually the oldest.
 */
public class WaitingRequests {

    private final int limit;
    private final Set<Object> places = new LinkedHashSet<>();

    public WaitingRequests(int limit) {
        this.limit = limit;
    }

    synchronized Object enter() {
        if (this.places.size() >= this.limit) {
            Iterator<Object> oldestFirst = this.places.iterator();
            oldestFirst.next();
            oldestFirst.remove();
        }
        Object place = new Object();
        this.places.add(place);
        return place;
    }

    /** @return false if it has to give way */
    synchronized boolean mayStay(Object place) {
        return this.places.contains(place);
    }

    synchronized void leave(Object place) {
        this.places.remove(place);
    }

}
