package org.capnproto;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class CapabilityCopyTest {

    private static Capability.Client newClient() {
        return new Capability.Client(new Capability.Server() {
            @Override
            protected DispatchCallResult dispatchCall(
                    long interfaceId,
                    short methodId,
                    CallContext<AnyPointer.Reader,
                            AnyPointer.Builder> context) {
                return result(READY_NOW);
            }
        });
    }

    @Test
    public void testCopyCapabilityList() {
        var original = newClient();
        var unrelated = newClient();

        var src = new MessageBuilder()
                .getRoot(AnyPointer.factory);

        var dst = new MessageBuilder()
                .getRoot(AnyPointer.factory);

        var list = src.initAs(CapabilityList.factory, 1);
        list.set(0, original);

        // Populate destination capability table with a
        // different capability at the same index.
        assertEquals(0, dst.capTable.injectCap(unrelated.getHook()));

        assertSame(original.getHook(), src.capTable.extractCap(0));

        // Exercise WireHelpers.copyPointer().
        dst.setAs(AnyPointer.factory, src.asReader());

        var copied = dst.asReader()
                .getAs(CapabilityList.factory);

        assertEquals(1, copied.size());
        assertSame(original.getHook(), copied.get(0).getHook());
    }

    @Test
    public void testCopyInlineCompositeCapabilityList() {
        var original = newClient();
        var unrelated = newClient();

        var src = new MessageBuilder()
                .getRoot(AnyPointer.factory);

        var dst = new MessageBuilder()
                .getRoot(AnyPointer.factory);

        // Create a list of structs containing one data word
        // and one pointer word per element.
        var list = WireHelpers.initStructListPointer(
                ListBuilder::new,
                src.capTable,
                src.pointer,
                src.segment,
                1,
                new StructSize((short) 1, (short) 1));

        list._setLongElement(0, 42L);

        WireHelpers.setCapabilityPointer(
                list.segment,
                list.capTable,
                list.ptr / Constants.BYTES_PER_WORD + 1,
                original.getHook());

        assertEquals(0, dst.capTable.injectCap(unrelated.getHook()));

        assertSame(original.getHook(), src.capTable.extractCap(0));

        // Exercise the INLINE_COMPOSITE branch of copyPointer().
        dst.setAs(AnyPointer.factory, src.asReader());

        var copied = dst.asReader()
                .getAs(CapabilityList.factory);

        assertEquals(1, copied.size());
        assertEquals(42L, copied._getLongElement(0));
        assertSame(original.getHook(), copied.get(0).getHook());
    }
}