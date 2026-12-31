package io.syncyolyrics;

import static org.junit.Assert.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import org.junit.Test;

import java.io.IOException;

public class TimelineTest {
    @Test
    public void wordsFollowLaterLineEditsAndUndo() throws Exception {
        Timeline t = new Timeline("[00:01]a message $3\n[00:04]next".getBytes(UTF_8), "", 0);
        assertFalse(t.setWords(0, new long[] {1000, 1800, 4100}));
        assertTrue(t.setWords(0, new long[] {1200, 1700, 2200}));
        assertFalse(t.shift(1, 1, -2000));
        assertTrue(t.shift(0, 0, -50));
        assertEquals(1, t.wordAt(0, 1650));
        assertTrue(
                new String(t.export(), UTF_8)
                        .contains("[00:01.150]<00:01.150>a <00:01.650>message <00:02.150>$3"));
        Timeline imported = new Timeline(t.export(), "", 0);
        assertEquals(1, imported.wordAt(0, 1650));
        t.undo();
        t.undo();
        assertFalse(t.changed());
    }

    private Timeline timeline() throws IOException {
        return new Timeline(
                ("[ar:Fixture]\n[offset:200]\n[00:01.20]<00:01.20>A <00:01.75>word\n"
                                + "[00:04.20]Second\n[00:08.20][00:13.20]Repeated\n[00:20.20]End")
                        .getBytes(UTF_8),
                "1200d,4200p",
                0);
    }

    @Test
    public void clockOffsetAppliesOnceAndWordTagsMoveWithLine() throws Exception {
        Timeline t = timeline();
        assertEquals(5, t.size());
        assertEquals('d', t.marks[0]);
        assertEquals('p', t.marks[1]);
        assertEquals(1000, t.at(0));
        assertEquals(-1, t.index(999));
        assertEquals(0, t.index(1000));
        assertTrue(t.shift(0, 0, -50));
        String edited = new String(t.export(), UTF_8);
        assertTrue(edited.contains("[ar:Fixture]"));
        assertTrue(edited.contains("[offset:0]"));
        assertTrue(edited.contains("[00:00.950]<00:00.950>A <00:01.500>word"));
        assertEquals(950, new Timeline(t.export(), "", 0).at(0));
        t.undo();
        assertFalse(t.changed());
        assertTrue(new String(t.export(), UTF_8).contains("[offset:200]"));
    }

    @Test
    public void verseShiftAndDriftPreserveOrderAndAllowUndo() throws Exception {
        Timeline t = timeline();
        assertFalse(t.shift(1, 2, 5000));
        assertFalse(t.shift(1, 2, -3000));
        assertTrue(t.shift(1, 2, 50));
        assertEquals(8050, t.at(2));
        assertEquals(13000, t.at(3));
        assertTrue(new String(t.export(), UTF_8).contains("[00:08.050][00:13.000]Repeated"));
        t.reset();
        assertTrue(t.stretch(0, 4, 0, 1900));
        assertEquals(8700, t.at(2));
        assertEquals(21900, t.at(4));
        assertEquals(2, t.index(8701));
        t.undo();
        assertEquals(8000, t.at(2));
        t.undo();
        assertEquals(8050, t.at(2));
    }

    @Test
    public void repeatedTagsAndUntimedMetadata() throws Exception {
        byte[] source = "[ti:Title]\n[00:03.2]A\n[00:03.2]B\n[00:04.00]\n[00:05]C".getBytes(UTF_8);
        Timeline t = new Timeline(source, "", 100);
        assertEquals(2, t.size());
        assertEquals("A / B", t.label(0));
        assertTrue(new String(t.export(), UTF_8).contains("[00:04.100]"));
        assertThrows(
                IOException.class,
                () -> new Timeline("[ar:Artist]\n[00:05.00]".getBytes(UTF_8), "", 0));
    }
}
