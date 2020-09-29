// Copyright (c) 2013-2014 Sandstorm Development Group, Inc. and contributors
// Licensed under the MIT License:
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
// THE SOFTWARE.

package org.capnproto;

public final class AnyPointer {
    public static final class Factory
            implements PointerFactory<Builder, Reader>,
                       SetPointerBuilder<Builder, Reader>
    {
        public final Reader fromPointerReader(SegmentReader segment, int pointer, int nestingLimit) {
            return new Reader(segment, pointer, nestingLimit);
        }
        public final Reader fromPointerReader(SegmentReader segment, CapTableReader capTable, int pointer, int nestingLimit) {
            var result = new Reader(segment, pointer, nestingLimit);
            result.capTable = capTable;
            return result;
        }
        public final Builder fromPointerBuilder(SegmentBuilder segment, int pointer) {
            return new Builder(segment, pointer);
        }
        public final Builder fromPointerBuilder(SegmentBuilder segment, CapTableBuilder capTable, int pointer) {
            var result = new Builder(segment, pointer);
            result.capTable = capTable;
            return result;
        }
        public final Builder initFromPointerBuilder(SegmentBuilder segment, int pointer, int elementCount) {
            Builder result = new Builder(segment, pointer);
            result.clear();
            return result;
        }
        public void setPointerBuilder(SegmentBuilder segment, int pointer, Reader value) {
            if (value.isNull()) {
                WireHelpers.zeroObject(segment, pointer);
                WireHelpers.zeroPointerAndFars(segment, pointer);
            }
            else {
                WireHelpers.copyPointer(segment, pointer, value.segment, value.pointer, value.nestingLimit);
            }
        }
    }
    public static final Factory factory = new Factory();

    public final static class Reader {
        final SegmentReader segment;
        final int pointer; // offset in words
        final int nestingLimit;
        CapTableReader capTable;

        public Reader(SegmentReader segment, int pointer, int nestingLimit) {
            this.segment = segment;
            this.pointer = pointer;
            this.nestingLimit = nestingLimit;
        }

        final Reader imbue(CapTableReader capTable) {
            var result = new Reader(segment, pointer, nestingLimit);
            result.capTable = capTable;
            return result;
        }

        public final boolean isNull() {
            return WirePointer.isNull(this.segment.buffer.getLong(this.pointer * Constants.BYTES_PER_WORD));
        }

        public final <T> T getAs(FromPointerReader<T> factory) {
            return factory.fromPointerReader(this.segment, this.capTable, this.pointer, this.nestingLimit);
        }

        public final Capability.Client getAsCapability() {
            return new Capability.Client(
                    WireHelpers.readCapabilityPointer(this.segment, capTable, this.pointer, 0));
        }

        public final ClientHook getPipelinedCap(PipelineOp[] ops) {
            for (var op: ops) {
                switch (op.type) {
                    case NOOP:
                        break;
                    case GET_POINTER_FIELD:
                        var index = op.pointerIndex;
                        // TODO getpointerfield
                        break;
                }
            }
            // TODO implement getPipelinedCap
            return null;
        }
    }

    public static final class Builder {
        final SegmentBuilder segment;
        final int pointer;
        CapTableBuilder capTable;

        public Builder(SegmentBuilder segment, int pointer) {
            this.segment = segment;
            this.pointer = pointer;
        }

        final Builder imbue(CapTableBuilder capTable) {
            var result = new Builder(segment, pointer);
            result.capTable = capTable;
            return result;
        }

        public final boolean isNull() {
            return WirePointer.isNull(this.segment.buffer.getLong(this.pointer * Constants.BYTES_PER_WORD));
        }

        public final <T> T getAs(FromPointerBuilder<T> factory) {
            return factory.fromPointerBuilder(this.segment, this.pointer);
        }

        public final <T> T initAs(FromPointerBuilder<T> factory) {
            return factory.initFromPointerBuilder(this.segment, this.pointer, 0);
        }

        public final <T> T initAs(FromPointerBuilder<T> factory, int elementCount) {
            return factory.initFromPointerBuilder(this.segment, this.pointer, elementCount);
        }

        public final <T, U> void setAs(SetPointerBuilder<T, U> factory, U reader) {
            factory.setPointerBuilder(this.segment, this.pointer, reader);
        }

        public final void setAsCapability(Capability.Client cap) {
            WireHelpers.setCapabilityPointer(this.segment, capTable, this.pointer, cap.hook);
        }

        public final Reader asReader() {
            return new Reader(segment, pointer, java.lang.Integer.MAX_VALUE);
        }

        public final void clear() {
            WireHelpers.zeroObject(this.segment, this.pointer);
            this.segment.buffer.putLong(this.pointer * 8, 0L);
        }
    }

}
