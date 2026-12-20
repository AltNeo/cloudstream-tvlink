package com.lagradost.cloudstream3.lanlink.noise;

import com.lagradost.cloudstream3.lanlink.session.PinnedIkReconnect;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.ByteValue;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.StackFrame;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.LaunchingConnector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.request.EventRequest;
import java.io.File;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.Test;
import static org.junit.Assert.*;

/** Observes otherwise unreachable constructor-owned copies after an exception. */
public class ConstructionCleanupTest {
    @Test(timeout = 30000)
    public void handshake_constructor_does_not_leave_failed_key_copies() throws Exception {
        observeFailure("handshake", NoiseHandshake.class.getName());
    }

    public static void assertReconnectCopiesCleared() throws Exception {
        observeFailure("reconnect", PinnedIkReconnect.class.getName());
    }

    private static String location(Class<?> type) throws Exception {
        return new File(type.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
    }

    private static void observeFailure(String scenario, String targetName) throws Exception {
        String classpath = Arrays.asList(
                location(ConstructionCleanupDebuggee.class), location(NoiseHandshake.class),
                location(Class.forName("kotlin.Unit")),
                location(Class.forName("com.lagradost.cloudstream3.lanlink.internal.bc.math.ec.rfc7748.X25519"))
        ).stream().distinct().collect(Collectors.joining(File.pathSeparator));
        LaunchingConnector connector = Bootstrap.virtualMachineManager().defaultConnector();
        Map<String, com.sun.jdi.connect.Connector.Argument> args = connector.defaultArguments();
        args.get("main").setValue(ConstructionCleanupDebuggee.class.getName() + " " + scenario);
        args.get("options").setValue("-cp \"" + classpath + "\"");
        VirtualMachine vm = connector.launch(args);
        try {
            var manager = vm.eventRequestManager();
            var prepare = manager.createClassPrepareRequest();
            prepare.addClassFilter(ConstructionCleanupDebuggee.class.getName());
            prepare.enable();
            var exceptions = manager.createExceptionRequest(null, true, true);
            exceptions.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            exceptions.enable();
            vm.resume();
            ObjectReference failed = null;
            long until = System.nanoTime() + 20_000_000_000L;
            while (System.nanoTime() < until) {
                EventSet events = vm.eventQueue().remove(1000);
                if (events == null) continue;
                try {
                    for (Event event : events) {
                        if (event instanceof ClassPrepareEvent) {
                            ReferenceType type = ((ClassPrepareEvent) event).referenceType();
                            var method = type.methodsByName("checkpoint").get(0);
                            manager.createBreakpointRequest(method.location()).enable();
                        } else if (event instanceof ExceptionEvent && failed == null) {
                            for (StackFrame frame : ((ExceptionEvent) event).thread().frames()) {
                                ObjectReference self = frame.thisObject();
                                if (self != null && self.referenceType().name().equals(targetName)) {
                                    failed = self;
                                    failed.disableCollection();
                                    break;
                                }
                            }
                        } else if (event instanceof BreakpointEvent) {
                            assertNotNull("constructor failure was not observed", failed);
                            if (scenario.equals("handshake")) {
                                assertCleared(failed, "localStaticPrivate");
                                assertCleared(failed, "localEphemeralPrivate");
                                ObjectReference psks = (ObjectReference) field(failed, "preSharedKeys");
                                if (psks != null) {
                                    ArrayReference elements = (ArrayReference) field(psks, "elementData");
                                    if (elements != null) for (var value : elements.getValues()) {
                                        if (value != null) assertArrayCleared((ArrayReference) value);
                                    }
                                }
                            } else {
                                assertCleared(failed, "localPrivate");
                                assertCleared(failed, "peerPublic");
                            }
                            return;
                        }
                    }
                } finally {
                    events.resume();
                }
            }
            fail("debuggee did not reach checkpoint");
        } finally {
            vm.dispose();
            vm.process().destroyForcibly();
        }
    }

    private static com.sun.jdi.Value field(ObjectReference object, String name) {
        return object.getValue(object.referenceType().fieldByName(name));
    }

    private static void assertCleared(ObjectReference object, String name) {
        ArrayReference array = (ArrayReference) field(object, name);
        if (array != null) assertArrayCleared(array);
    }

    private static void assertArrayCleared(ArrayReference array) {
        for (var value : array.getValues()) assertEquals(0, ((ByteValue) value).value());
    }
}

class ConstructionCleanupDebuggee {
    public static void main(String[] args) {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        try {
            if (args[0].equals("handshake")) {
                new NoiseEngine("Noise_XXpsk3_25519_ChaChaPoly_SHA256")
                        .newHandshake(NoiseRole.INITIATOR, new byte[0], key, null, Arrays.asList(key, key));
            } else {
                byte[] invalidPeer = new byte[31];
                Arrays.fill(invalidPeer, (byte) 9);
                new PinnedIkReconnect(key, invalidPeer);
            }
        } catch (Exception expected) {
            if (key[0] != 7) throw new AssertionError("caller key was modified");
            checkpoint();
        }
    }

    static void checkpoint() { }
}
