package org.codezaiku.drive;

import java.net.InetAddress;
import java.util.Locale;

/**
 * The most one run may spend ({@code codezaiku run --max-usd}): before each model call of the run (the working model's, the overseer's,
 * the compaction's, the hand-back's) the most that call can cost is worked out from the saved prices, the prompt as counted and the
 * completion at its token limit, and a call that could take the run's spend past the amount is not made ({@link Reached}). The question
 * is asked of each request as it is about to be sent ({@link #open}), and the request's most is held against the amount while it is in
 * flight, so two calls at once cannot both take what is left. What a request cost is added when its answer comes ({@link #settle}):
 * the figure the host gives where it gives one (OpenRouter's {@code usage.cost}), else the tokens the server counted at the saved
 * prices; nothing for an answer that says nothing was generated; its most for any other end.
 *
 * <p>A model with no prices saved cannot hold a ceiling, unless its calls cost nothing: a model whose id ends {@code :free}, or one
 * served from this machine or its own network (its address is localhost, a loopback, private, link-local or carrier-grade NAT address,
 * or a name that resolves only to such addresses) and not one of the metered APIs CodeZaiku knows. Any other model without prices is
 * refused before the run starts ({@link #pricesFor}).
 */
public final class Ceiling {

    /** A call that was not made because it could take the run past its ceiling. */
    public static final class Reached extends RuntimeException {
        public Reached(String message) { super(message); }
    }

    /** A run that asked for a ceiling on a model with no prices saved, refused before it starts: the message is the sentence a person reads. */
    public static final class Unpriced extends IllegalStateException {
        public Unpriced(String message) { super(message); }
    }

    /** Prices of a model whose calls cost nothing: the ceiling never binds on it. */
    public static final double[] FREE = new double[]{0, 0};

    private double amount;
    private double spent;
    private boolean stopped;
    /** Of {@code spent}, what was taken as a call's worst case because its cost never came back. */
    private double assumed;
    private boolean lastCall;
    private String why = "";
    private int calls;
    /** The most the requests in flight can cost, held against the amount until each one's cost is known. */
    private double pending;

    public Ceiling(double amount) { this.amount = amount; }

    public synchronized double amount() { return amount; }

    /**
     * Raises or lowers the ceiling mid-session (e.g. interactive chat {@code /budget}): keeps cumulative
     * {@code spent} intact and clears the stop state so subsequent calls can proceed under the new limit.
     */
    public synchronized void limit(double newAmount) {
        if (!Double.isFinite(newAmount) || newAmount <= 0)
            throw new IllegalArgumentException("budget must be a positive number");
        this.amount = newAmount;
        this.stopped = false;
        this.why = "";
        this.loweredSaid = false;
    }
    public synchronized double spent() { return spent; }
    /** Whether a call was held back: the run ended at the ceiling. */
    public synchronized boolean stopped() { return stopped; }
    public synchronized double assumed() { return assumed; }

    /**
     * A call that went out and whose cost never came back (it ran out of time, the connection broke after the send, an error body came
     * after generation began): counted at its worst case, the most the ceiling allowed it.
     */
    public synchronized void spendAssumed(double worst) {
        calls++;
        if (worst > 0) { spent += worst; assumed += worst; }
    }
    public synchronized int calls() { return calls; }

    /**
     * Before a call: the completion limit it may be sent with. The most a call can cost is {@code promptTokens} at the input price and
     * its completion limit at the output price. When that fits what is left of the amount, the call goes as asked. When it does not,
     * the limit is lowered to what is left after the prompt's worst case, as long as that leaves at least {@code floor} tokens for the
     * answer (the request then carries the lowered limit, so its worst case still holds); below the floor the call is not made, and
     * {@link Reached} says so in a sentence that names the floor. A limit at or under the floor is never lowered.
     */
    public synchronized int allow(double[] prices, long promptTokens, int maxTokens, int floor) {
        if (prices == null) return maxTokens;
        // once a call was held back the run is over: every later call of the run is held back too (a pass the loop starts within
        // itself, such as the research before the work, cannot swallow the stop), except the one hand-back asked for after the end
        if (stopped && !lastCall) throw new Reached(why);
        boolean wasLastCall = lastCall;
        double prompt = Math.max(0, promptTokens) * prices[0] / 1e6;
        double most = prompt + Math.max(0, maxTokens) * prices[1] / 1e6;
        double taken = spent + pending;
        if (taken + most <= amount + 1e-12) return maxTokens;
        int least = Math.min(Math.max(1, floor), maxTokens);
        long fits = prices[1] <= 0 ? maxTokens : (long) Math.floor((amount - taken - prompt) * 1e6 / prices[1] + 1e-9);
        if (fits >= least && fits < maxTokens) return (int) fits;
        boolean handBack = wasLastCall;
        String said = String.format(Locale.ROOT, "the next model call could cost up to $%.4f (%,d prompt tokens as counted, %,d at the completion limit) and "
                + "$%.4f of the $%.4f ceiling is spent%s; what is left does not cover the prompt and %,d completion tokens, the least a call is "
                + "made with, so it was not made", most, promptTokens, maxTokens, taken, amount,
                pending > 0 ? String.format(Locale.ROOT, " ($%.4f of it held for calls still in flight, at their most)", pending) : "", least);
        // Only mark the session permanently stopped when settled spend itself exhausts the ceiling.
        // If a concurrent background worker collides with a temporary in-flight hold (`pending > 0`)
        // while `spent` still covers the minimum call, refuse that call without poisoning the whole session.
        double minCallCost = prompt + least * prices[1] / 1e6;
        boolean transientContention = pending > 0 && spent + minCallCost <= amount + 1e-12;
        if (!handBack && !transientContention) { stopped = true; why = said; }   // a hand-back or transient hold does not kill the job
        throw new Reached(said);
    }

    /** One request that went out under the ceiling: the completion limit it was allowed and the most it can cost, held until settled. */
    public static final class Entry {
        private final int allowed;
        private final double most;
        private boolean settled;
        Entry(int allowed, double most) { this.allowed = allowed; this.most = most; }
        /** The completion limit the request goes with. */
        public int allowed() { return allowed; }
        /** The most it can cost: its prompt as counted and its limit, at the prices. */
        public double most() { return most; }
        public synchronized boolean settled() { return settled; }
    }

    /**
     * A request about to be sent: the ceiling's word on it ({@link #allow}), and when it may go, its most held against the amount
     * until {@link #settle} says what it cost.
     */
    public synchronized Entry open(double[] prices, long promptTokens, int maxTokens, int floor) {
        int allowed = allow(prices, promptTokens, maxTokens, floor);
        double most = prices == null ? 0 : (Math.max(0, promptTokens) * prices[0] + Math.max(0, allowed) * prices[1]) / 1e6;
        pending += most;
        return new Entry(allowed, most);
    }

    /**
     * The same request sent once more on a new connection, the first having found its connection closed: an entry of its own at the
     * same most, if that still fits what is left; else it is not sent again ({@link Reached}) and the run ends at its ceiling.
     */
    public synchronized Entry again(Entry previous) {
        if (stopped && !lastCall) throw new Reached(why);
        double taken = spent + pending;
        if (taken + previous.most > amount + 1e-12) {
            String said = String.format(Locale.ROOT, "the model call was to be sent again on a new connection and could cost up to $%.4f, and $%.4f of "
                    + "the $%.4f ceiling is spent; what is left does not cover it, so it was not sent again", previous.most, taken, amount);
            if (!lastCall) { stopped = true; why = said; }   // the hand-back's own resend that does not fit stops nothing, as allow() has it
            throw new Reached(said);
        }
        pending += previous.most;
        return new Entry(previous.allowed, previous.most);
    }

    /** How a request ended, for what it is counted at. */
    public enum Ended {
        /** The answer said what it cost (its usage): counted at that. */
        COUNTED,
        /** The answer says nothing was generated (a refusal, a rate limit, a server busy before it began): not counted. */
        NOTHING_GENERATED,
        /** Any other end (no answer, a broken connection, an answer without usage, an error after generation began): counted at its most. */
        UNKNOWN
    }

    /** What a request cost, now that it ended: {@code dollars} for {@link Ended#COUNTED}, its most for {@link Ended#UNKNOWN}. Once per entry. */
    public synchronized void settle(Entry e, Ended how, double dollars) {
        if (e == null) return;
        synchronized (e) { if (e.settled) return; e.settled = true; }
        pending = Math.max(0, pending - e.most);
        switch (how) {
            case COUNTED -> spend(dollars);
            case UNKNOWN -> spendAssumed(e.most);
            case NOTHING_GENERATED -> { }
        }
    }

    /** The most the requests in flight can cost, as held now. */
    public synchronized double pending() { return pending; }

    private boolean loweredSaid;

    /** True the first time a call of the run is sent with a lowered limit: the run's log says so once. */
    public synchronized boolean firstLowering() { boolean first = !loweredSaid; loweredSaid = true; return first; }

    /**
     * The calls from now until {@link #lastCallOver} are the run's last, asked for after the run has ended (the hand-back): each
     * request of it is made if it fits what is left (a resend too), and one that does not fit does not mark the run stopped.
     */
    public synchronized void lastCall() { lastCall = true; }

    /** The hand-back is over: a later call of a run that stopped at its ceiling is held back again. */
    public synchronized void lastCallOver() { lastCall = false; }

    /** After a call: what it cost. */
    public synchronized void spend(double dollars) {
        calls++;
        if (dollars > 0) spent += dollars;
    }

    /**
     * The prices the ceiling holds a model to: its saved prices; {@link #FREE} for a model whose calls cost nothing (see the class note).
     * A model with neither cannot hold a ceiling: {@link Unpriced}, with the sentence a person reads.
     */
    public static double[] pricesFor(SavedModels.Entry entry, String model, String drive) {
        if (model != null && model.endsWith(":free")) return FREE;
        if (entry != null && entry.prices() != null) return entry.prices();
        String address = drive != null ? drive : entry == null ? null : entry.drive();
        if (!SavedModels.hosted(address) && ownNetwork(address)) return FREE;
        String name = entry == null || entry.name() == null || entry.name().isBlank() ? null : entry.name();
        throw new Unpriced("A ceiling on what the run may spend (--max-usd) needs the prices of the model it runs on, and "
                + (model == null ? "this model" : model) + " has none saved. Save them, dollars per million tokens in and out, with: codezaiku model set "
                + (name == null ? "<name>" : name) + " --prices <in>/<out>" + (name == null ? " (after codezaiku model add <name> " + (address == null ? "<address>" : address) + " " + (model == null ? "<model id>" : model) + ")" : "")
                + ". A model on this machine or its own network costs nothing and needs none.");
    }

    /**
     * The distiller seat ({@code CODEZAIKU_DISTILLER_URL}: the stronger model that sketches the wiring and localizes a stuck run) makes
     * its calls without the drive and without token counts, so they cannot be priced: a run with a ceiling refuses it unless its calls
     * cost nothing, an address on this machine or its own network ({@link Unpriced}). Nothing when the seat is not set.
     */
    public static void distillerCostsNothing(String url) {
        if (url == null || url.isBlank()) return;
        if (!SavedModels.hosted(url) && ownNetwork(url)) return;
        throw new Unpriced("A ceiling on what the run may spend (--max-usd) holds for every paid call of the run, and the distiller seat at "
                + url + " (the setting CODEZAIKU_DISTILLER_URL) is not on this machine or its own network, so what its calls cost cannot be "
                + "known. Run without that setting (codezaiku config unset CODEZAIKU_DISTILLER_URL) or without --max-usd.");
    }

    /** Whether an address is this machine or its own network, by its host: see the class note. */
    public static boolean ownNetwork(String address) {
        String host = DriveClient.hostOf(address);
        if (host == null || host.isBlank()) return false;
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.equals("localhost") || h.endsWith(".localhost")) return true;
        try {
            InetAddress[] all = InetAddress.getAllByName(h);
            if (all.length == 0) return false;
            for (InetAddress a : all) if (!local(a)) return false;
            return true;
        } catch (Exception e) {
            return false;   // a name that does not resolve is not known to be ours
        }
    }

    private static boolean local(InetAddress a) {
        if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) return (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;   // 100.64.0.0/10, carrier-grade NAT (a tailnet's addresses)
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;                            // fc00::/7, unique local
    }
}
