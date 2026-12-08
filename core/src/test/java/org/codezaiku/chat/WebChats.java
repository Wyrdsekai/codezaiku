package org.codezaiku.chat;

/**
 * A test's web chat ended with the test: its server stopped, then each project's chat ended (a thread of its own, which begins its
 * project's guard and starts the guard's helper; the server's stop leaves it running) and waited for, so that nothing of it starts a
 * program in a later class's time. The chat is ended as taking its project off the list ends it: by an interrupt.
 */
final class WebChats {
    private WebChats() { }

    static void end(WebChat web) throws InterruptedException {
        web.stop();
        for (WebChat.Loop l : web.projects()) {
            Thread t = l.thread;
            if (t == null) continue;
            // an interrupt the chat's start takes in passing is lost (it then waits for the person), so it is sent until the chat ends
            long until = System.currentTimeMillis() + 15_000;
            while (t.isAlive() && System.currentTimeMillis() < until) { t.interrupt(); t.join(100); }
            if (t.isAlive()) throw new AssertionError("the chat of " + l.name() + " did not end with the test");
        }
    }
}
