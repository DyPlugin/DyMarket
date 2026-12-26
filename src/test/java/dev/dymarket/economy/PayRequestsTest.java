package dev.dymarket.economy;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class PayRequestsTest {
    final AtomicLong now = new AtomicLong(1_000);
    final PayRequests requests = new PayRequests(now::get);
    final UUID alice = UUID.randomUUID(), bob = UUID.randomUUID(), carl = UUID.randomUUID();

    @Test void aRequestIsAnsweredOnce() {
        assertTrue(requests.open(alice, "Alice", bob, "money", 500, 10_000));
        assertFalse(requests.open(alice, "Alice", bob, "money", 90_000, 10_000), "the amount cannot change while bob reads it");
        PayRequests.Request request = requests.find(bob, null);
        assertEquals(500, request.amount());
        assertNull(requests.find(alice, null), "only the receiver sees it");
        assertTrue(requests.take(request));
        assertFalse(requests.take(request), "a second accept pays nothing");
        assertNull(requests.find(bob, null));
    }

    @Test void theNameChoosesBetweenRequestsAndTheNewestComesFirst() {
        requests.open(alice, "Alice", bob, "money", 1, 10_000);
        now.addAndGet(1);
        requests.open(carl, "Carl", bob, "credits", 2, 10_000);
        assertEquals("Carl", requests.find(bob, null).fromName());
        assertEquals("Alice", requests.find(bob, "ALICE").fromName());
        assertNull(requests.find(bob, "Dora"));
        requests.forget(carl);
        assertEquals(1, requests.waiting(bob).size());
    }

    @Test void requestsRunOutAndARefusedPaymentCanBeTriedAgain() {
        requests.open(alice, "Alice", bob, "money", 1, 10_000);
        PayRequests.Request request = requests.find(bob, null);
        assertTrue(requests.take(request));
        requests.putBack(request);
        assertEquals(request, requests.find(bob, null), "bob had too little money and may try again");
        now.addAndGet(10_000);
        assertNull(requests.find(bob, null));
        requests.putBack(request);
        assertNull(requests.find(bob, null), "too late");
        assertTrue(requests.open(alice, "Alice", bob, "money", 2, 10_000));
    }
}
