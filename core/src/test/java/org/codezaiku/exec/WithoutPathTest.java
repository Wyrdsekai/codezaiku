package org.codezaiku.exec;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The stand-ins' folder as the job's bash takes it on PATH: on Windows, Git Bash splits PATH at ':' and wants /c/… (unproven on a real Windows machine). */
class WithoutPathTest {
    @Test void aWindowsFolderIsWrittenAsGitBashResolvesIt() {
        assertEquals("/c/Users/a/.codezaiku/envs/proj-1/without/bin", Without.bashPath("C:\\Users\\a\\.codezaiku\\envs\\proj-1\\without\\bin", true));
        assertEquals("/d/x", Without.bashPath("D:\\x", true));
        assertEquals("/home/user/x/bin", Without.bashPath("/home/user/x/bin", false), "elsewhere the folder as it is");
    }
}
