package org.client.scrcpy.decoder;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class VideoOutputTest {
    private final List<String> releases = new ArrayList<>();

    private VideoOutput output(boolean direct) {
        return new VideoOutput(direct, (index, render) -> releases.add(index + (render ? " render" : " drop")));
    }

    @Test
    public void directDrainsWithoutWaitingThenSleepsWhenIdle() {
        VideoOutput output = output(true);
        assertTrue(output.timeoutUs() > 0);
        output.accept(3, true, false);
        assertEquals(0, output.timeoutUs());
        output.accept(4, true, false);
        output.accept(5, true, false);
        output.accept(-1, false, false);
        assertEquals(Arrays.asList("3 drop", "4 drop", "5 render"), releases);
        assertTrue(output.timeoutUs() > 0);
        output.accept(-1, false, false);
        assertEquals(3, releases.size());
    }

    @Test
    public void forwardedRendersEachFrameImmediately() {
        VideoOutput output = output(false);
        output.accept(0, true, false);
        assertTrue(output.timeoutUs() > 0);
        output.accept(1, true, false);
        assertEquals(Arrays.asList("0 render", "1 render"), releases);
    }

    @Test
    public void emptyEndDoesNotReplaceLastFrame() {
        VideoOutput output = output(true);
        output.accept(0, true, false);
        output.accept(1, false, true);
        output.discard();
        assertEquals(Arrays.asList("1 drop", "0 render"), releases);
    }

    @Test
    public void endWithPictureRendersAndShutdownDropsPendingFrameOnlyOnce() {
        VideoOutput output = output(true);
        output.accept(0, true, true);
        output.accept(1, true, false);
        output.discard();
        output.discard();
        assertEquals(Arrays.asList("0 render", "1 drop"), releases);
    }
}
