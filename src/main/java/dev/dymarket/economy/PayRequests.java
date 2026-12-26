package dev.dymarket.economy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Open payment requests ({@code /pay request}). They live in memory only: a request moves no money, and accepting it
 * makes a normal payment. A player has one open request per receiver, so the amount cannot change between the moment
 * the receiver reads it and the moment they accept it.
 */
public final class PayRequests {
    /** {@code from} asks {@code to} for {@code amount} minor units of {@code currency}. */
    public record Request(UUID from, String fromName, UUID to, String currency, long amount, long expires) { }

    private record Pair(UUID from, UUID to) { }

    private final Map<Pair, Request> open = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public PayRequests() {
        this(System::currentTimeMillis);
    }

    PayRequests(LongSupplier clock) {
        this.clock = clock;
    }

    /** Opens a request; false when this player already has one open with the same receiver. */
    public boolean open(UUID from, String fromName, UUID to, String currency, long amount, long lifetimeMillis) {
        prune();
        Request request = new Request(from, fromName, to, currency, amount, clock.getAsLong() + lifetimeMillis);
        return open.putIfAbsent(new Pair(from, to), request) == null;
    }

    /** Requests waiting for a player, newest first. */
    public List<Request> waiting(UUID to) {
        prune();
        List<Request> list = new ArrayList<>();
        for (Request request : open.values()) if (request.to().equals(to)) list.add(request);
        list.sort(Comparator.comparingLong(Request::expires).reversed());
        return list;
    }

    /** The newest request waiting for a player, or the one from {@code fromName}; null when there is none. */
    public Request find(UUID to, String fromName) {
        for (Request request : waiting(to)) if (fromName == null || request.fromName().equalsIgnoreCase(fromName)) return request;
        return null;
    }

    /** Takes a request out; true for one caller only, so it can be paid once. */
    public boolean take(Request request) {
        return open.remove(new Pair(request.from(), request.to()), request);
    }

    /** Puts a request back whose payment was refused, unless its time is over or a new one is open. */
    public void putBack(Request request) {
        if (request.expires() > clock.getAsLong()) open.putIfAbsent(new Pair(request.from(), request.to()), request);
    }

    /** Drops the requests a player opened (they left). */
    public void forget(UUID from) {
        open.keySet().removeIf(pair -> pair.from().equals(from));
    }

    private void prune() {
        long now = clock.getAsLong();
        open.values().removeIf(request -> request.expires() <= now);
    }
}
