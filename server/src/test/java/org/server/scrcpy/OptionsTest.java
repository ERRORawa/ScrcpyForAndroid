package org.server.scrcpy;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OptionsTest {
    @Test
    public void lanModeIsOptionalAndSerializedAsNinthArgument() {
        String[] oldArgs = {
                "127.0.0.1", "1080", "1000000", "true", "true",
                "h264", "-", "60"
        };
        assertFalse(Options.createOptions(oldArgs).isLanMode());

        Options options = Options.createOptions(oldArgs);
        options.setLanMode(true);
        String[] args = options.optionsToArgs();
        assertTrue(args.length >= 9);
        assertTrue(Options.createOptions(args).isLanMode());
    }
}
