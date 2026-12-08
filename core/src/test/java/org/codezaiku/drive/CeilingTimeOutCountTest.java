package org.codezaiku.drive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.codezaiku.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 11, a count whose request runs out of the drive's time limit (30 seconds, the least the setting takes), so it takes about half a minute:
 * moved from {@link CeilingCountTest} as it was, a class of its own so that a run with forks puts it beside the others (the other such
 * count is {@link CeilingRecoveryTimeOutTest}'s).
 */
class CeilingTimeOutCountTest extends CeilingStandIn {

    /** The reviewer's first sequence: a 503, then a 429, then a resend that runs out of time. The last is counted at its most; the two busy answers generated nothing. */
    @Test void aResendAfterBusyAnswersThatThenRunsOutOfTimeIsCountedAtItsMost() {
        script.addAll(List.of("503", "429", "hold"));
        Ceiling c = new Ceiling(100);
        assertThrows(RuntimeException.class, () -> new DriveClient(url(), "m").ceiling(c, PRICES).chat(ask("hello"), null, 100));
        assertEquals(3, bodies.size(), "the first send, the resend after the 503 and the one after the 429");
        assertEquals(0.1, c.spent(), 1e-9, "the third ran out of time: counted at its most, 100 completion tokens at $0.001");
        assertEquals(0.1, c.assumed(), 1e-9);
        assertEquals(1, c.calls(), "one request counted: the busy answers are not");
        assertEquals(0.0, c.pending(), 1e-12, "nothing is held once the call is over");
    }
}
