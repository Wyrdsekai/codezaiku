package org.codezaiku.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;

/**
 * A job of {@code code}, {@code review} or {@code ask} as the tasks extension ({@code io.modelcontextprotocol/tasks}) and job_status say
 * it, read from its folder ({@link McpJobs}) by whichever server process is asked. A job's states as a task's:
 * <ul>
 *   <li>started (its process alive, its first status file not there yet), and running (starting, waiting for a place in line, running,
 *       checking, ending): {@code working}, its status message a few plain words from the status file;</li>
 *   <li>ended: {@code completed}, its result the job's document as a tool's result; a document whose status is "failed", or a job that
 *       was ended (its document {@code interrupted}), is {@code completed} with {@code isError} (a task's own {@code failed} is for a
 *       JSON-RPC fault, and a job's failure is a tool's error);</li>
 *   <li>ended by {@code tasks/cancel} (or, for a job a call waited for, by its server's end): {@code cancelled}, also when it was ended
 *       before it could write its end;</li>
 *   <li>dead (its process gone, no end written): {@code completed} with {@code isError}, its result saying so with what its status file
 *       last held.</li>
 * </ul>
 * No job asks its caller anything, so a task is never {@code input_required}, and {@code tasks/update} is acknowledged. The lifetime told
 * ({@code ttlMs}, from the task's creation) is the days a job's folder is kept: while the job works, those days (its folder is never
 * removed while it works); once it has ended, the time it ran and those days, which is when its folder is removed. {@code notifications/tasks}
 * are not sent.
 */
final class TaskAnswers {
    private TaskAnswers() { }

    private static final ObjectMapper M = new ObjectMapper();

    /** How often a client should ask, in milliseconds. */
    static final int POLL_MS = 5_000;

    /** An id that opens nothing, of any kind: one answer for every reason. */
    static final class NoSuchTask extends RuntimeException {
        NoSuchTask() { super(McpJobs.NO_SUCH_TASK); }
    }

    static McpJobs.Job open(String id) {
        McpJobs.Job j = McpJobs.open(id);
        if (j == null) throw new NoSuchTask();
        return j;
    }

    /** The task a call that started a job is answered with: the job's id, its state now, its times, its lifetime and polling. */
    static ObjectNode created(McpJobs.Job job, McpJobs.State st) {
        ObjectNode t = task(job, st, false);
        t.put("resultType", "task");
        return t;
    }

    /** tasks/get: the task as the job stands, with its result once it has ended. */
    static ObjectNode get(String id) {
        McpJobs.Job j = open(id);
        ObjectNode t = task(j, McpJobs.state(j), true);
        return Modern.complete(t);
    }

    /** tasks/cancel: the job's process ended when it is still running and still that job; acknowledged with nothing, whatever it was. */
    static ObjectNode cancel(String id) {
        McpJobs.cancel(open(id));
        return Modern.complete(M.createObjectNode());
    }

    /** The task of a job, without a resultType: status, status message, times, lifetime, polling, and with {@code withResult} its result. */
    static ObjectNode task(McpJobs.Job j, McpJobs.State st, boolean withResult) {
        ObjectNode t = M.createObjectNode();
        t.put("taskId", j.id());
        String status, message;
        switch (st.phase()) {
            case STARTING -> { status = "working"; message = "starting"; }
            case RUNNING -> { status = "working"; message = McpJobs.said(st.status()); }
            case ENDED -> {
                boolean cancelled = st.cancelled() && st.document().path("interrupted").asBoolean(false);
                status = cancelled ? "cancelled" : "completed";
                message = cancelled ? endedBy(j) : "ended: " + st.document().path("status").asText("");
            }
            default -> {   // dead: ended by a cancel before it could write its end (its way out not yet in place), or gone on its own
                status = st.cancelled() ? "cancelled" : "completed";
                message = st.cancelled() ? endedBy(j) : "its process is gone and it wrote no end";
            }
        }
        t.put("status", status);
        if (!message.isBlank()) t.put("statusMessage", message);
        t.put("createdAt", st.created().toString());
        t.put("lastUpdatedAt", st.updated().toString());
        // its lifetime from its creation: while it works, at least the days a folder is kept (a working job's folder is never removed);
        // once it has ended, exactly until its folder is removed, the days after its end
        boolean over = st.phase() == McpJobs.Phase.ENDED || st.phase() == McpJobs.Phase.DEAD;
        t.put("ttlMs", McpJobs.keptMs() + (over ? Math.max(0, st.updated().toEpochMilli() - st.created().toEpochMilli()) : 0));
        if (status.equals("working")) t.put("pollIntervalMs", POLL_MS);
        if (withResult && status.equals("completed")) t.set("result", Modern.complete(document(st)));
        return t;
    }

    /** Who ended a cancelled job, as its mark says: tasks/cancel, its waiting call given up, or the end of the server that waited for it. */
    static String endedBy(McpJobs.Job j) {
        try {
            String mark = Files.readString(j.dir().resolve("cancelled"));
            if (mark.contains(McpJobs.BY_SERVER)) return "ended when the server that waited for it ended";
            if (mark.contains(McpJobs.BY_CALL)) return "ended when the call that waited for it was given up";
        } catch (IOException | RuntimeException e) { /* as a cancel */ }
        return "ended by tasks/cancel";
    }

    /** A job's document as a tool's result: as structured content and as its text; an error when it failed, was ended, or died. */
    static ObjectNode document(McpJobs.State st) {
        ObjectNode doc = st.document() != null ? st.document() : M.createObjectNode().put("status", "failed").put("error", "the job has no document");
        ObjectNode r = M.createObjectNode();
        String text;
        try { text = M.writerWithDefaultPrettyPrinter().writeValueAsString(doc); } catch (Exception e) { text = doc.toString(); }
        r.putArray("content").addObject().put("type", "text").put("text", text);
        r.set("structuredContent", doc);
        r.put("isError", "failed".equals(doc.path("status").asText()) || doc.path("interrupted").asBoolean(false));   // a dead job's is "failed"
        return r;
    }

    /** job_status of a job read from its folder: running (how long, and its status in a few words), or its document once it has ended. */
    static ObjectNode status(McpJobs.Job j) {
        McpJobs.State st = McpJobs.state(j);
        if (st.phase() == McpJobs.Phase.STARTING || st.phase() == McpJobs.Phase.RUNNING) {
            long secs = (System.currentTimeMillis() - st.created().toEpochMilli()) / 1000;
            String said = st.phase() == McpJobs.Phase.STARTING ? "starting" : McpJobs.said(st.status());
            ObjectNode r = M.createObjectNode();
            r.putArray("content").addObject().put("type", "text").put("text", "status: running (" + secs + "s elapsed): " + said);
            ObjectNode s = r.putObject("structuredContent");
            s.put("jobId", j.id()).put("state", "running").put("said", said);
            if (st.status() != null) s.set("statusFile", st.status());
            r.put("isError", false);
            return r;
        }
        return document(st);
    }
}
