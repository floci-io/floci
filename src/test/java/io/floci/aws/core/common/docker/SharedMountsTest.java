package io.floci.aws.core.common.docker;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SharedMountsTest {

    @Test
    void thenExecMakesMountsSharedWarnsOnStderrAndExecsTheProgramWithItsArguments() {
        assertEquals("mount --make-rshared / || echo 'floci: WARN: mount --make-rshared / failed; "
                        + "CSI drivers may not work' >&2; exec /bin/prog \"$@\"",
                SharedMounts.thenExec("/bin/prog", "CSI drivers may not work"));
    }
}
