// Copyright (c) 2013-2015 Sandstorm Development Group, Inc. and contributors
// Licensed under the MIT License.
package org.capnproto;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Java port of the original C++ capnpc-java code generator.
 *
 * <p>The generator consumes a {@link Schema.CodeGeneratorRequest.Reader} produced by the
 * canonical C++ {@code capnp compile} frontend. Only code generation itself lives here; schema
 * parsing and validation are still performed by {@code capnp}.</p>
 */
public final class Generator {
    private static final long OUTER_CLASSNAME_ANNOTATION_ID = 0x9b066bb4881f7cd3L;
    private static final long PACKAGE_ANNOTATION_ID = 0x9ee4c8f803b3b596L;

    private final Schema.CodeGeneratorRequest.Reader request;
    private final Map<Long, Schema.Node.Reader> nodes = new HashMap<>();
    private final Map<Long, EncodedNode> encodedNodes = new HashMap<>();

    public Generator(final Schema.CodeGeneratorRequest.Reader request) {
        this.request = Objects.requireNonNull(request);
        for (final Schema.Node.Reader node : request.getNodes()) {
            nodes.put(node.getId(), node);
        }
    }

    // ---------------------------------------------------------------------------------------------

    private static final class EncodedNode {
        final byte[] bytes;
        final Schema.Node.Reader reader;

        EncodedNode(final byte[] bytes, final Schema.Node.Reader reader) {
            this.bytes = bytes;
            this.reader = reader;
        }
    }

    private static final class SchemaRef {
        final long id;
        final Schema.Node.Reader proto;
        final Map<Long, ScopeBinding> bindings;
        final boolean unbound;

        SchemaRef(final long id, final Schema.Node.Reader proto,
                  final Map<Long, ScopeBinding> bindings, final boolean unbound) {
            this.id = id;
            this.proto = proto;
            this.bindings = bindings;
            this.unbound = unbound;
        }
    }

    private static final class ScopeBinding {
        final boolean unbound;
        final List<TypeRef> args;

        private ScopeBinding(final boolean unbound, final List<TypeRef> args) {
            this.unbound = unbound;
            this.args = args;
        }

        static ScopeBinding unbound() {
            return new ScopeBinding(true, List.of());
        }

        static ScopeBinding bound(final List<TypeRef> args) {
            return new ScopeBinding(false, args);
        }
    }

    private static final class TypeRef {
        enum Kind {
            VOID, BOOL, INT8, INT16, INT32, INT64, UINT8, UINT16, UINT32, UINT64,
            FLOAT32, FLOAT64, TEXT, DATA, LIST, ENUM, STRUCT, INTERFACE, ANY_POINTER
        }

        final Kind kind;
        final TypeRef element;
        final SchemaRef schema;
        final long scopeId;
        final int paramIndex;

        private TypeRef(final Kind kind, final TypeRef element, final SchemaRef schema,
                        final long scopeId, final int paramIndex) {
            this.kind = kind;
            this.element = element;
            this.schema = schema;
            this.scopeId = scopeId;
            this.paramIndex = paramIndex;
        }

        static TypeRef primitive(final Kind kind) {
            return new TypeRef(kind, null, null, 0, 0);
        }

        static TypeRef list(final TypeRef element) {
            return new TypeRef(Kind.LIST, element, null, 0, 0);
        }

        static TypeRef schema(final Kind kind, final SchemaRef schema) {
            return new TypeRef(kind, null, schema, 0, 0);
        }

        static TypeRef anyPointer() {
            return new TypeRef(Kind.ANY_POINTER, null, null, 0, 0);
        }

        static TypeRef brandParameter(final long scopeId, final int paramIndex) {
            return new TypeRef(Kind.ANY_POINTER, null, null, scopeId, paramIndex);
        }

        boolean isBrandParameter() {
            return kind == Kind.ANY_POINTER && scopeId != 0;
        }

        TypeRef elementType() {
            return element;
        }
    }

    private static final class DiscriminantChecks {
        String has = "";
        String check = "";
        String set = "";
        String readerIsDef = "";
        String builderIsDef = "";
    }

    private static final class FieldText {
        final String readerMethodDecls;
        final String builderMethodDecls;

        FieldText(final String readerMethodDecls, final String builderMethodDecls) {
            this.readerMethodDecls = readerMethodDecls;
            this.builderMethodDecls = builderMethodDecls;
        }
    }

    private static final class NodeText {
        final String outerTypeDef;
        final String capnpSchemaDefs;

        NodeText(final String outerTypeDef, final String capnpSchemaDefs) {
            this.outerTypeDef = outerTypeDef;
            this.capnpSchemaDefs = capnpSchemaDefs;
        }
    }

    private static final class FileText {
        final String outerClassname;
        final String source;

        FileText(final String outerClassname, final String source) {
            this.outerClassname = outerClassname;
            this.source = source;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Schema helpers

    private Schema.Node.Reader node(final long id) {
        final Schema.Node.Reader node = nodes.get(id);
        if (node == null) {
            throw new GeneratorException("no schema node loaded for id 0x" + Long.toHexString(id));
        }
        return node;
    }

    private SchemaRef defaultSchema(final long id) {
        return new SchemaRef(id, node(id), Map.of(), false);
    }

    private SchemaRef unboundSchema(final long id) {
        final Schema.Node.Reader node = node(id);
        return new SchemaRef(id, node, Map.of(), node.getIsGeneric());
    }

    private SchemaRef bindSchema(final long id, final Schema.Brand.Reader brand, final SchemaRef parent) {
        if (brand.getScopes().size() == 0) {
            return defaultSchema(id);
        }
        final Map<Long, ScopeBinding> result = new HashMap<>();
        for (final Schema.Brand.Scope.Reader scope : brand.getScopes()) {
            final long scopeId = scope.getScopeId();
            if (scope.isBind()) {
                final List<TypeRef> args = new ArrayList<>();
                for (final Schema.Brand.Binding.Reader binding : scope.getBind()) {
                    if (binding.isType()) {
                        args.add(interpretType(parent, binding.getType()));
                    } else {
                        args.add(TypeRef.anyPointer());
                    }
                }
                result.put(scopeId, ScopeBinding.bound(args));
            } else if (scope.isInherit()) {
                if (parent.unbound) {
                    result.put(scopeId, ScopeBinding.unbound());
                } else {
                    final ScopeBinding parentBinding = parent.bindings.get(scopeId);
                    if (parentBinding != null) {
                        result.put(scopeId, parentBinding);
                    } else {
                        result.put(scopeId, ScopeBinding.bound(List.of()));
                    }
                }
            }
        }
        return new SchemaRef(id, node(id), result, false);
    }

    private List<TypeRef> getBrandArgumentsAtScope(final SchemaRef schema, final long scopeId) {
        final Schema.Node.Reader proto = schema.proto;
        if (!proto.getIsGeneric()) {
            throw new GeneratorException("Not a generic type: " + proto.getDisplayName().toString());
        }
        final ScopeBinding binding = schema.bindings.get(scopeId);
        if (binding != null) {
            if (binding.unbound) {
                return brandParameters(scopeId);
            }
            return binding.args;
        }
        if (schema.unbound) {
            return brandParameters(scopeId);
        }
        return List.of();
    }

    private List<TypeRef> brandParameters(final long scopeId) {
        final Schema.Node.Reader scopeNode = nodes.get(scopeId);
        final int count = scopeNode == null ? 0 : scopeNode.getParameters().size();
        final List<TypeRef> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            result.add(TypeRef.brandParameter(scopeId, i));
        }
        return result;
    }

    private TypeRef getBrandArgument(final SchemaRef schema, final long scopeId, final int index) {
        final List<TypeRef> args = getBrandArgumentsAtScope(schema, scopeId);
        if (index < args.size()) {
            return args.get(index);
        }
        return TypeRef.anyPointer();
    }

    private List<String> getTypeParameters(final SchemaRef schema) {
        final List<String> result = new ArrayList<>();
        if (schema.proto.getScopeId() != 0) {
            result.addAll(getTypeParameters(defaultSchema(schema.proto.getScopeId())));
        }
        final String hexId = Long.toHexString(schema.proto.getId());
        for (final Schema.Node.Parameter.Reader parameter : schema.proto.getParameters()) {
            result.add(parameter.getName().toString() + "_" + hexId);
        }
        return result;
    }

    private List<String> getTypeArguments(final SchemaRef leaf, final SchemaRef schema,
                                          final String suffix) {
        final List<String> result = new ArrayList<>();
        if (schema.proto.getScopeId() != 0) {
            result.addAll(getTypeArguments(leaf, defaultSchema(schema.proto.getScopeId()), suffix));
        }
        final int count = schema.proto.getParameters().size();
        for (int i = 0; i < count; i++) {
            result.add(typeName(getBrandArgument(leaf, schema.proto.getId(), i), suffix));
        }
        return result;
    }

    private List<String> getFactoryArguments(final SchemaRef leaf, final SchemaRef schema) {
        final List<String> result = new ArrayList<>();
        if (schema.proto.getScopeId() != 0) {
            result.addAll(getFactoryArguments(leaf, defaultSchema(schema.proto.getScopeId())));
        }
        final int count = schema.proto.getParameters().size();
        for (int i = 0; i < count; i++) {
            result.add(makeFactoryArg(getBrandArgument(leaf, schema.proto.getId(), i)));
        }
        return result;
    }

    private String annotationText(final Schema.Node.Reader node, final long annotationId) {
        for (final Schema.Annotation.Reader annotation : node.getAnnotations()) {
            if (annotation.getId() == annotationId) {
                return annotation.getValue().getText().toString();
            }
        }
        return null;
    }

    private String javaFullName(final SchemaRef schema) {
        final Schema.Node.Reader proto = schema.proto;
        if (proto.getScopeId() == 0) {
            final String packageName = annotationText(proto, PACKAGE_ANNOTATION_ID);
            final String classNameAnnotation = annotationText(proto, OUTER_CLASSNAME_ANNOTATION_ID);
            if (packageName == null || packageName.isEmpty()) {
                throw new GeneratorException(proto.getDisplayName().toString()
                        + ": no Java package name found. See java.capnp.");
            }
            if (classNameAnnotation == null || classNameAnnotation.isEmpty()) {
                throw new GeneratorException(proto.getDisplayName().toString()
                        + ": no Java outer classname found. See java.capnp.");
            }
            return packageName + "." + toTitleCase(classNameAnnotation);
        }
        final SchemaRef parent = defaultSchema(proto.getScopeId());
        for (final Schema.Node.NestedNode.Reader nested : parent.proto.getNestedNodes()) {
            if (nested.getId() == proto.getId()) {
                return javaFullName(parent) + "." + nested.getName().toString();
            }
        }
        throw new GeneratorException(
                "A schema Node's supposed scope did not contain the node as a NestedNode.");
    }

    private TypeRef interpretType(final SchemaRef parent, final Schema.Type.Reader proto) {
        switch (proto.which()) {
            case VOID: return TypeRef.primitive(TypeRef.Kind.VOID);
            case BOOL: return TypeRef.primitive(TypeRef.Kind.BOOL);
            case INT8: return TypeRef.primitive(TypeRef.Kind.INT8);
            case INT16: return TypeRef.primitive(TypeRef.Kind.INT16);
            case INT32: return TypeRef.primitive(TypeRef.Kind.INT32);
            case INT64: return TypeRef.primitive(TypeRef.Kind.INT64);
            case UINT8: return TypeRef.primitive(TypeRef.Kind.UINT8);
            case UINT16: return TypeRef.primitive(TypeRef.Kind.UINT16);
            case UINT32: return TypeRef.primitive(TypeRef.Kind.UINT32);
            case UINT64: return TypeRef.primitive(TypeRef.Kind.UINT64);
            case FLOAT32: return TypeRef.primitive(TypeRef.Kind.FLOAT32);
            case FLOAT64: return TypeRef.primitive(TypeRef.Kind.FLOAT64);
            case TEXT: return TypeRef.primitive(TypeRef.Kind.TEXT);
            case DATA: return TypeRef.primitive(TypeRef.Kind.DATA);
            case LIST:
                return TypeRef.list(interpretType(parent, proto.getList().getElementType()));
            case ENUM: {
                final Schema.Type.Enum.Reader e = proto.getEnum();
                return TypeRef.schema(TypeRef.Kind.ENUM,
                        bindSchema(e.getTypeId(), e.getBrand(), parent));
            }
            case STRUCT: {
                final Schema.Type.Struct.Reader s = proto.getStruct();
                return TypeRef.schema(TypeRef.Kind.STRUCT,
                        bindSchema(s.getTypeId(), s.getBrand(), parent));
            }
            case INTERFACE: {
                final Schema.Type.Interface.Reader i = proto.getInterface();
                return TypeRef.schema(TypeRef.Kind.INTERFACE,
                        bindSchema(i.getTypeId(), i.getBrand(), parent));
            }
            case ANY_POINTER: {
                final Schema.Type.AnyPointer.Reader any = proto.getAnyPointer();
                if (any.isUnconstrained()) {
                    return TypeRef.anyPointer();
                } else if (any.isParameter()) {
                    final Schema.Type.AnyPointer.Parameter.Reader p = any.getParameter();
                    return getBrandArgument(parent, p.getScopeId(), p.getParameterIndex());
                } else {
                    // Implicit method parameters are not currently supported by capnpc-java.
                    return TypeRef.anyPointer();
                }
            }
            default:
                throw new GeneratorException("unknown schema type: " + proto.which());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Names and literals

    private static String spaces(final int n) {
        return "  ".repeat(Math.max(0, n));
    }

    private static String toUpperCase(final String name) {
        final StringBuilder result = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            final char c = name.charAt(i);
            if ('a' <= c && c <= 'z') {
                result.append((char) (c - 'a' + 'A'));
            } else if (result.length() > 0 && 'A' <= c && c <= 'Z') {
                result.append('_').append(c);
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }

    private static String toTitleCase(final String name) {
        if (name.isEmpty()) {
            return name;
        }
        final char[] chars = name.toCharArray();
        if ('a' <= chars[0] && chars[0] <= 'z') {
            chars[0] = (char) (chars[0] - 'a' + 'A');
        }
        return new String(chars);
    }

    private String typeName(final TypeRef type, final String suffix) {
        switch (type.kind) {
            case VOID: return "org.capnproto.Void";
            case BOOL: return "boolean";
            case INT8: return "byte";
            case INT16: return "short";
            case INT32: return "int";
            case INT64: return "long";
            case UINT8: return "byte";
            case UINT16: return "short";
            case UINT32: return "int";
            case UINT64: return "long";
            case FLOAT32: return "float";
            case FLOAT64: return "double";
            case TEXT: return "org.capnproto.Text." + suffix;
            case DATA: return "org.capnproto.Data." + suffix;
            case ENUM: return javaFullName(type.schema);
            case STRUCT: {
                if (type.schema.proto.getIsGeneric()) {
                    final List<String> typeArgs = getTypeArguments(type.schema, type.schema, suffix);
                    return javaFullName(type.schema) + "." + suffix + "<"
                            + String.join(", ", typeArgs) + ">";
                }
                return javaFullName(type.schema) + "." + suffix;
            }
            case INTERFACE:
                return javaFullName(type.schema);
            case LIST: {
                final TypeRef elementType = type.element;
                switch (elementType.kind) {
                    case VOID: return "org.capnproto.PrimitiveList.Void." + suffix;
                    case BOOL: return "org.capnproto.PrimitiveList.Boolean." + suffix;
                    case INT8:
                    case UINT8: return "org.capnproto.PrimitiveList.Byte." + suffix;
                    case INT16:
                    case UINT16: return "org.capnproto.PrimitiveList.Short." + suffix;
                    case INT32:
                    case UINT32: return "org.capnproto.PrimitiveList.Int." + suffix;
                    case INT64:
                    case UINT64: return "org.capnproto.PrimitiveList.Long." + suffix;
                    case FLOAT32: return "org.capnproto.PrimitiveList.Float." + suffix;
                    case FLOAT64: return "org.capnproto.PrimitiveList.Double." + suffix;
                    case STRUCT: {
                        final String inner = typeName(elementType, suffix);
                        return "org.capnproto.StructList." + suffix + "<" + inner + ">";
                    }
                    case TEXT: return "org.capnproto.TextList." + suffix;
                    case DATA: return "org.capnproto.DataList." + suffix;
                    case ENUM: {
                        final String inner = typeName(elementType, suffix);
                        return "org.capnproto.EnumList." + suffix + "<" + inner + ">";
                    }
                    case LIST: {
                        final String inner = typeName(elementType, suffix);
                        return "org.capnproto.ListList." + suffix + "<" + inner + ">";
                    }
                    case INTERFACE:
                    case ANY_POINTER:
                        throw new GeneratorException("unimplemented");
                    default:
                        throw new GeneratorException("unreachable");
                }
            }
            case ANY_POINTER: {
                if (type.isBrandParameter()) {
                    final Schema.Node.Reader scopeNode = node(type.scopeId);
                    final String paramName = scopeNode.getParameters()
                            .get(type.paramIndex).getName().toString();
                    return paramName + "_" + Long.toHexString(type.scopeId) + "_" + suffix;
                }
                return "org.capnproto.AnyPointer." + suffix;
            }
            default:
                throw new GeneratorException("unreachable");
        }
    }

    private String makeFactoryArg(final TypeRef type) {
        switch (type.kind) {
            case TEXT:
                return "org.capnproto.Text.factory";
            case DATA:
                return "org.capnproto.Data.factory";
            case ANY_POINTER:
                if (type.isBrandParameter()) {
                    final Schema.Node.Reader scopeNode = node(type.scopeId);
                    final String paramName = scopeNode.getParameters()
                            .get(type.paramIndex).getName().toString();
                    return paramName + "_" + Long.toHexString(type.scopeId) + "_Factory";
                }
                return "org.capnproto.AnyPointer.factory";
            case STRUCT: {
                final SchemaRef structSchema = type.schema;
                if (structSchema.proto.getIsGeneric()) {
                    final List<String> factoryArgs = getFactoryArguments(structSchema, structSchema);
                    return javaFullName(structSchema) + ".newFactory("
                            + String.join(",", factoryArgs) + ")";
                }
                return typeName(type, "factory");
            }
            case LIST: {
                final TypeRef elementType = type.element;
                switch (elementType.kind) {
                    case STRUCT: {
                        final SchemaRef elementStructSchema = elementType.schema;
                        if (elementStructSchema.proto.getIsGeneric()) {
                            final List<String> factoryArgs =
                                    getFactoryArguments(elementStructSchema, elementStructSchema);
                            return "new org.capnproto.StructList.Factory<"
                                    + typeName(elementType, "Builder") + ", "
                                    + typeName(elementType, "Reader") + ">("
                                    + javaFullName(elementStructSchema) + ".newFactory("
                                    + String.join(",", factoryArgs) + "))";
                        }
                        return typeName(elementType, "listFactory");
                    }
                    case LIST:
                        return "new org.capnproto.ListList.Factory<"
                                + typeName(elementType, "Builder") + ", "
                                + typeName(elementType, "Reader") + ">("
                                + makeFactoryArg(elementType) + ")";
                    case ENUM:
                        return "new org.capnproto.EnumList.Factory<"
                                + typeName(elementType, "") + ">("
                                + typeName(elementType, "") + ".values())";
                    default:
                        return typeName(type, "factory");
                }
            }
            default:
                throw new GeneratorException("unreachable");
        }
    }

    private String literalValue(final TypeRef type, final Schema.Value.Reader value) {
        switch (value.which()) {
            case VOID: return "org.capnproto.Void.VOID";
            case BOOL: return value.getBool() ? "true" : "false";
            case INT8: return Byte.toString(value.getInt8());
            case INT16: return Short.toString(value.getInt16());
            case INT32: return Integer.toString(value.getInt32());
            case INT64: return Long.toString(value.getInt64()) + "L";
            case UINT8: return Byte.toString(value.getUint8());
            case UINT16: return Short.toString(value.getUint16());
            case UINT32: return Integer.toString(value.getUint32());
            case UINT64: return Long.toString(value.getUint64()) + "L";
            case FLOAT32: return formatFloat(value.getFloat32(), true);
            case FLOAT64: return formatFloat(value.getFloat64(), false);
            case ENUM: {
                final SchemaRef enumSchema = type.schema;
                final Schema.Node.Enum.Reader eenum = enumSchema.proto.getEnum();
                final int enumValue = value.getEnum();
                if (enumValue < eenum.getEnumerants().size()) {
                    return javaFullName(enumSchema) + "."
                            + toUpperCase(eenum.getEnumerants().get(enumValue).getName().toString());
                }
                return "static_cast<" + javaFullName(enumSchema) + ">(" + enumValue + ")";
            }
            case TEXT:
            case DATA:
            case STRUCT:
            case INTERFACE:
            case LIST:
            case ANY_POINTER:
                throw new GeneratorException("literalValue() can only be used on primitive types.");
            default:
                throw new GeneratorException("unreachable");
        }
    }

    private static String formatFloat(final double value, final boolean isFloat32) {
        String s;
        if (isFloat32) {
            s = Float.toString((float) value);
        } else {
            s = Double.toString(value);
        }
        if (s.contains("E")) {
            int ePos = s.indexOf('E');
            String mantissa = s.substring(0, ePos);
            String exponent = s.substring(ePos + 1);
            if (mantissa.endsWith(".0")) {
                mantissa = mantissa.substring(0, mantissa.length() - 2);
            }
            if (exponent.startsWith("+")) {
                exponent = exponent.substring(1);
            }
            s = mantissa + "e" + exponent;
        } else if (s.endsWith(".0")) {
            s = s.substring(0, s.length() - 2);
        }
        if (isFloat32) {
            s += "f";
        }
        return s;
    }

    // ---------------------------------------------------------------------------------------------
    // Slots and field generation

    private enum Section { NONE, DATA, POINTERS }

    private static final class Slot {
        final Schema.Type.Which whichType;
        final int offset;

        Slot(final Schema.Type.Which whichType, final int offset) {
            this.whichType = whichType;
            this.offset = offset;
        }

        private int typeSizeBits() {
            switch (whichType) {
                case BOOL: return 1;
                case INT8: case UINT8: return 8;
                case INT16: case UINT16: case ENUM: return 16;
                case INT32: case UINT32: case FLOAT32: return 32;
                case INT64: case UINT64: case FLOAT64: return 64;
                default: throw new GeneratorException("Should only be called for data types.");
            }
        }

        private Section section() {
            return sectionFor(whichType);
        }

        boolean isSupersetOf(final Slot other) {
            final Section section = section();
            if (section != other.section()) return false;
            switch (section) {
                case NONE: return true;
                case DATA: {
                    final int bits = typeSizeBits();
                    final int start = offset * bits;
                    final int otherBits = other.typeSizeBits();
                    final int otherStart = other.offset * otherBits;
                    return start <= otherStart && otherStart + otherBits <= start + bits;
                }
                case POINTERS:
                    return offset == other.offset;
                default:
                    throw new GeneratorException("unreachable");
            }
        }

        static int compare(final Slot a, final Slot b) {
            final Section section = a.section();
            final Section otherSection = b.section();
            if (section.ordinal() < otherSection.ordinal()) return -1;
            if (section.ordinal() > otherSection.ordinal()) return 1;
            switch (section) {
                case NONE: return 0;
                case DATA: {
                    final int bits = a.typeSizeBits();
                    final int start = a.offset * bits;
                    final int otherBits = b.typeSizeBits();
                    final int otherStart = b.offset * otherBits;
                    if (start < otherStart) return -1;
                    if (start > otherStart) return 1;
                    return Integer.compare(otherBits, bits);
                }
                case POINTERS:
                    return Integer.compare(a.offset, b.offset);
                default:
                    throw new GeneratorException("unreachable");
            }
        }
    }

    private static int typeSizeBits(final Schema.Type.Which whichType) {
        switch (whichType) {
            case BOOL: return 1;
            case INT8: case UINT8: return 8;
            case INT16: case UINT16: case ENUM: return 16;
            case INT32: case UINT32: case FLOAT32: return 32;
            case INT64: case UINT64: case FLOAT64: return 64;
            default: throw new GeneratorException("Should only be called for data types.");
        }
    }

    private static Section sectionFor(final Schema.Type.Which whichType) {
        switch (whichType) {
            case VOID: return Section.NONE;
            case BOOL: case INT8: case INT16: case INT32: case INT64:
            case UINT8: case UINT16: case UINT32: case UINT64:
            case FLOAT32: case FLOAT64: case ENUM:
                return Section.DATA;
            case TEXT: case DATA: case LIST: case STRUCT:
            case INTERFACE: case ANY_POINTER:
                return Section.POINTERS;
            default:
                throw new GeneratorException("unreachable");
        }
    }

    private static String maskType(final Schema.Type.Which whichType) {
        switch (whichType) {
            case BOOL: return "boolean";
            case INT8: case UINT8: return "byte";
            case INT16: case UINT16: return "short";
            case INT32: case UINT32: return "int";
            case INT64: case UINT64: return "long";
            case FLOAT32: return "int";
            case FLOAT64: return "long";
            case ENUM: return "short";
            default: throw new GeneratorException("Should only be called for data types.");
        }
    }

    private static String maskZeroLiteral(final Schema.Type.Which whichType) {
        switch (whichType) {
            case BOOL: return "false";
            case INT8: case UINT8: return "(byte)0";
            case INT16: case UINT16: case ENUM: return "(short)0";
            case INT32: case UINT32: case FLOAT32: return "0";
            case INT64: case UINT64: case FLOAT64: return "0L";
            default: throw new GeneratorException("Should only be called for data types.");
        }
    }

    private void getSlots(final SchemaRef schema, final List<Slot> slots) {
        final Schema.Node.Struct.Reader structProto = schema.proto.getStruct();
        if (structProto.getDiscriminantCount() > 0) {
            slots.add(new Slot(Schema.Type.Which.UINT16, structProto.getDiscriminantOffset()));
        }
        for (final Schema.Field.Reader field : structProto.getFields()) {
            if (field.isSlot()) {
                final Schema.Field.Slot.Reader slot = field.getSlot();
                slots.add(new Slot(slot.getType().which(), slot.getOffset()));
            } else if (field.isGroup()) {
                getSlots(defaultSchema(field.getGroup().getTypeId()), slots);
            }
        }
    }

    private List<Slot> getSortedSlots(final SchemaRef schema) {
        final List<Slot> slots = new ArrayList<>();
        getSlots(schema, slots);
        slots.sort(Slot::compare);
        final List<Slot> result = new ArrayList<>();
        Slot prevSlot = new Slot(Schema.Type.Which.VOID, 0);
        for (final Slot slot : slots) {
            if (prevSlot.isSupersetOf(slot)) {
                continue;
            }
            result.add(slot);
            prevSlot = slot;
        }
        return result;
    }

    private DiscriminantChecks makeDiscriminantChecks(final String scope,
                                                      final String memberName,
                                                      final SchemaRef containingStruct,
                                                      final int indent) {
        final int discrimOffset =
                containingStruct.proto.getStruct().getDiscriminantOffset();
        final String titleCase = toTitleCase(memberName);
        final String upperCase = toUpperCase(memberName);
        final DiscriminantChecks result = new DiscriminantChecks();
        result.has = spaces(indent)
                + "  if (which() != " + scope + "Which." + upperCase + ") return false;\n";
        result.check = spaces(indent)
                + "  assert which() == " + scope + "Which." + upperCase + ":\n"
                + spaces(indent) + "              \"Must check which() before get()ing a union member.\";\n";
        result.set = spaces(indent) + "  _setShortField(" + discrimOffset + ", (short)"
                + scope + "Which." + upperCase + ".ordinal());\n";
        result.readerIsDef = spaces(indent) + "public final boolean is" + titleCase + "() {\n"
                + spaces(indent) + "  return which() == " + scope + "Which." + upperCase + ";\n"
                + spaces(indent) + "}\n";
        result.builderIsDef = spaces(indent) + "public final boolean is" + titleCase + "() {\n"
                + spaces(indent) + "  return which() == " + scope + "Which." + upperCase + ";\n"
                + spaces(indent) + "}\n";
        return result;
    }

    private String makeEnumGetter(final SchemaRef enumSchema, final int offset,
                                  final String defaultMaskParam, final int indent) {
        final Schema.Node.Enum.Reader eenum = enumSchema.proto.getEnum();
        final StringBuilder sb = new StringBuilder();
        sb.append(spaces(indent)).append("switch(_getShortField(").append(offset)
                .append(defaultMaskParam).append(")) {\n");
        int ordinal = 0;
        for (final Schema.Enumerant.Reader e : eenum.getEnumerants()) {
            sb.append(spaces(indent + 1)).append("case ").append(ordinal).append(" : return ")
                    .append(javaFullName(enumSchema)).append(".")
                    .append(toUpperCase(e.getName().toString())).append(";\n");
            ordinal++;
        }
        sb.append(spaces(indent + 1)).append("default: return ")
                .append(javaFullName(enumSchema)).append("._NOT_IN_SCHEMA;\n");
        sb.append(spaces(indent)).append("}\n");
        return sb.toString();
    }

    private int fieldDefaultOffset(final long containingNodeId, final int fieldIndex) {
        final Schema.Node.Reader copied = encodedNode(containingNodeId).reader;
        final Schema.Field.Reader field = copied.getStruct().getFields().get(fieldIndex);
        final Schema.Value.Reader value = field.getSlot().getDefaultValue();
        return valueOffset(value);
    }

    private int constValueOffset(final long constNodeId) {
        final Schema.Node.Reader copied = encodedNode(constNodeId).reader;
        return valueOffset(copied.getConst().getValue());
    }

    private static int valueOffset(final Schema.Value.Reader value) {
        final int pointerWord = value.pointers;
        if (value.isText() || value.isData()) {
            final long wirePointer = value.segment.get(pointerWord);
            return WirePointer.target(pointerWord, wirePointer);
        }
        return pointerWord;
    }

    private final class FieldContext {
        final SchemaRef containingStruct;
        final int indent;
        final String titleCase;
        final DiscriminantChecks unionDiscrim;
        final Schema.Type.Which rawType;
        final TypeRef fieldType;
        final String readerType;
        final String builderType;
        final String defaultMask;
        final int defaultOffset;
        final int defaultSize;
        final int offset;
        final long typeId;

        FieldContext(final SchemaRef containingStruct, final Schema.Field.Reader proto,
                     final int fieldIndex, final int indent,
                     final DiscriminantChecks unionDiscrim) {
            this.containingStruct = containingStruct;
            this.indent = indent;
            this.unionDiscrim = unionDiscrim;
            this.titleCase = toTitleCase(proto.getName().toString());
            final Schema.Field.Slot.Reader slot = proto.getSlot();
            this.rawType = slot.getType().which();
            final Schema.Value.Reader defaultBody = slot.getDefaultValue();
            this.fieldType = interpretType(containingStruct, slot.getType());
            this.readerType = typeName(fieldType, "Reader");
            this.builderType = typeName(fieldType, "Builder");
            this.offset = slot.getOffset();
            this.typeId = containingStruct.id;
            final DefaultValueInfo defaults = defaultInfo(containingStruct.id, fieldIndex,
                    rawType, defaultBody);
            this.defaultMask = defaults.mask;
            this.defaultOffset = defaults.offset;
            this.defaultSize = defaults.size;
        }

        String defaultMaskParam() {
            return defaultMask.isEmpty() ? "" : ", " + defaultMask;
        }

        String defaultStructParams() {
            return defaultOffset == 0 ? "null, 0"
                    : "Schemas.b_" + Long.toHexString(typeId) + ", " + defaultOffset;
        }

        String defaultBlobParams() {
            return defaultOffset == 0 ? "null, 0, 0"
                    : "Schemas.b_" + Long.toHexString(typeId) + ".buffer, "
                    + defaultOffset + ", " + defaultSize;
        }
    }

    private static final class DefaultValueInfo {
        final String mask;
        final int offset;
        final int size;

        DefaultValueInfo(final String mask, final int offset, final int size) {
            this.mask = mask;
            this.offset = offset;
            this.size = size;
        }
    }

    private static boolean isPrimitiveOrEnum(final Schema.Type.Which rawType) {
        switch (rawType) {
            case VOID:
            case BOOL:
            case INT8:
            case INT16:
            case INT32:
            case INT64:
            case UINT8:
            case UINT16:
            case UINT32:
            case UINT64:
            case FLOAT32:
            case FLOAT64:
            case ENUM:
                return true;
            default:
                return false;
        }
    }

    private static String primitiveDefaultMask(final Schema.Type.Which rawType,
                                               final Schema.Value.Reader defaultBody) {
        switch (rawType) {
            case BOOL:
                return defaultBody.getBool() ? "(boolean)true" : "";
            case INT8: {
                final byte value = defaultBody.getInt8();
                return value == 0 ? "" : "(byte)" + value;
            }
            case INT16: {
                final short value = defaultBody.getInt16();
                return value == 0 ? "" : "(short)" + value;
            }
            case INT32: {
                final int value = defaultBody.getInt32();
                return value == 0 ? "" : "(int)" + value;
            }
            case INT64: {
                final long value = defaultBody.getInt64();
                return value == 0 ? "" : "(long)" + value + "L";
            }
            case UINT8: {
                final byte value = defaultBody.getUint8();
                return value == 0 ? "" : "(byte)" + value;
            }
            case UINT16: {
                final short value = defaultBody.getUint16();
                return value == 0 ? "" : "(short)" + value;
            }
            case UINT32: {
                final int value = defaultBody.getUint32();
                return value == 0 ? "" : "(int)" + value;
            }
            case UINT64: {
                final long value = defaultBody.getUint64();
                return value == 0 ? "" : "(long)" + value + "L";
            }
            case ENUM: {
                final short value = defaultBody.getEnum();
                return value == 0 ? "" : "(short)" + value;
            }
            case FLOAT32: {
                final float value = defaultBody.getFloat32();
                return value == 0 ? "" : Integer.toString(Float.floatToRawIntBits(value));
            }
            case FLOAT64: {
                final double value = defaultBody.getFloat64();
                return value == 0 ? ""
                        : Long.toString(Double.doubleToRawLongBits(value)) + "L";
            }
            default:
                return "";
        }
    }

    private DefaultValueInfo defaultInfo(final long ownerId, final int fieldIndex,
                                         final Schema.Type.Which rawType,
                                         final Schema.Value.Reader defaultBody) {
        final String mask = primitiveDefaultMask(rawType, defaultBody);
        switch (rawType) {
            case TEXT:
                if (defaultBody.hasText()) {
                    return new DefaultValueInfo(mask,
                            fieldDefaultOffset(ownerId, fieldIndex), defaultBody.getText().size());
                }
                break;
            case DATA:
                if (defaultBody.hasData()) {
                    return new DefaultValueInfo(mask,
                            fieldDefaultOffset(ownerId, fieldIndex), defaultBody.getData().size());
                }
                break;
            case STRUCT:
                if (defaultBody.hasStruct()) {
                    return new DefaultValueInfo(mask,
                            fieldDefaultOffset(ownerId, fieldIndex), 0);
                }
                break;
            case LIST:
                if (defaultBody.hasList()) {
                    return new DefaultValueInfo(mask,
                            fieldDefaultOffset(ownerId, fieldIndex), 0);
                }
                break;
            case ANY_POINTER:
                if (defaultBody.hasAnyPointer()) {
                    return new DefaultValueInfo(mask,
                            fieldDefaultOffset(ownerId, fieldIndex), 0);
                }
                break;
            case VOID:
            case BOOL:
            case INT8:
            case INT16:
            case INT32:
            case INT64:
            case UINT8:
            case UINT16:
            case UINT32:
            case UINT64:
            case FLOAT32:
            case FLOAT64:
            case ENUM:
            case INTERFACE:
                break;
            default:
                throw new GeneratorException("unknown field type");
        }
        return new DefaultValueInfo(mask, 0, 0);
    }

    private DiscriminantChecks unionDiscriminant(final String scope,
                                                 final SchemaRef containingStruct,
                                                 final Schema.Field.Reader proto,
                                                 final int indent) {
        if (proto.getDiscriminantValue() != Schema.Field.NO_DISCRIMINANT) {
            return makeDiscriminantChecks(scope, proto.getName().toString(),
                    containingStruct, indent + 1);
        }
        return new DiscriminantChecks();
    }

    private FieldText makeFieldText(final String scope,
                                    final SchemaRef containingStruct,
                                    final Schema.Field.Reader proto,
                                    final int fieldIndex,
                                    final int indent) {
        final DiscriminantChecks unionDiscrim =
                unionDiscriminant(scope, containingStruct, proto, indent);
        if (proto.isGroup()) {
            return makeGroupFieldText(scope, proto, unionDiscrim, indent);
        }
        final FieldContext context =
                new FieldContext(containingStruct, proto, fieldIndex, indent, unionDiscrim);
        if (isPrimitiveOrEnum(context.rawType)) {
            return makePrimitiveFieldText(context);
        }
        switch (context.rawType) {
            case ANY_POINTER:
                return makeAnyPointerFieldText(context);
            case STRUCT:
                return makeStructFieldText(context);
            case TEXT:
            case DATA:
                return makeBlobFieldText(context);
            case LIST:
                return makeListFieldText(context);
            case INTERFACE:
                throw new GeneratorException("interfaces unimplemented");
            default:
                throw new GeneratorException("unreachable field kind");
        }
    }

    private FieldText makeGroupFieldText(final String scope, final Schema.Field.Reader proto,
                                         final DiscriminantChecks unionDiscrim, final int indent) {
        final String titleCase = toTitleCase(proto.getName().toString());
        final List<Slot> slots = getSortedSlots(defaultSchema(proto.getGroup().getTypeId()));
        final StringBuilder reader = new StringBuilder();
        reader.append(unionDiscrim.readerIsDef);
        reader.append(spaces(indent)).append("  public ").append(titleCase)
                .append(".Reader get").append(titleCase).append("() {\n");
        reader.append(spaces(indent)).append("    return new ").append(scope).append(titleCase)
                .append(".Reader(segment, data, pointers, dataSize, pointerCount, nestingLimit);\n");
        reader.append(spaces(indent)).append("  }\n\n");

        final StringBuilder builder = new StringBuilder();
        builder.append(unionDiscrim.builderIsDef);
        builder.append(spaces(indent)).append("  public final ").append(titleCase)
                .append(".Builder get").append(titleCase).append("() {\n");
        builder.append(spaces(indent)).append("    return new ").append(scope).append(titleCase)
                .append(".Builder(segment, data, pointers, dataSize, pointerCount);\n");
        builder.append(spaces(indent)).append("  }\n");
        builder.append(spaces(indent)).append("  public final ").append(titleCase)
                .append(".Builder init").append(titleCase).append("() {\n");
        builder.append(unionDiscrim.set);
        for (final Slot slot : slots) {
            switch (sectionFor(slot.whichType)) {
                case NONE:
                    break;
                case DATA:
                    builder.append(spaces(indent)).append("    _set")
                            .append(toTitleCase(maskType(slot.whichType))).append("Field(")
                            .append(slot.offset).append(",")
                            .append(maskZeroLiteral(slot.whichType)).append(");\n");
                    break;
                case POINTERS:
                    builder.append(spaces(indent)).append("    _clearPointerField(")
                            .append(slot.offset).append(");\n");
                    break;
            }
        }
        builder.append("  return new ").append(scope).append(titleCase)
                .append(".Builder(segment, data, pointers, dataSize, pointerCount);\n");
        builder.append(spaces(indent)).append("  }\n\n");
        return new FieldText(reader.toString(), builder.toString());
    }

    private FieldText makePrimitiveFieldText(final FieldContext context) {
        final StringBuilder reader = new StringBuilder();
        final StringBuilder builder = new StringBuilder();
        final String titleCase = context.titleCase;
        final String indent = spaces(context.indent);
        final String defaultMaskParam = context.defaultMaskParam();

        final String getBody;
        if (context.rawType == Schema.Type.Which.ENUM) {
            getBody = makeEnumGetter(context.fieldType.schema, context.offset,
                    defaultMaskParam, context.indent + 2);
        } else if (context.rawType == Schema.Type.Which.VOID) {
            getBody = indent + "    return org.capnproto.Void.VOID;\n";
        } else {
            getBody = indent + "    return _get" + toTitleCase(context.readerType)
                    + "Field(" + context.offset + defaultMaskParam + ");\n";
        }
        reader.append(context.unionDiscrim.readerIsDef);
        reader.append(indent).append("  public final ").append(context.readerType)
                .append(" get").append(titleCase).append("() {\n");
        reader.append(context.unionDiscrim.check);
        reader.append(getBody);
        reader.append(indent).append("  }\n\n");

        builder.append(context.unionDiscrim.builderIsDef);
        builder.append(indent).append("  public final ").append(context.builderType)
                .append(" get").append(titleCase).append("() {\n");
        builder.append(context.unionDiscrim.check);
        if (context.rawType == Schema.Type.Which.ENUM) {
            builder.append(makeEnumGetter(context.fieldType.schema, context.offset,
                    defaultMaskParam, context.indent + 2));
        } else if (context.rawType == Schema.Type.Which.VOID) {
            builder.append(indent).append("    return org.capnproto.Void.VOID;\n");
        } else {
            builder.append(indent).append("    return _get")
                    .append(toTitleCase(context.builderType)).append("Field(")
                    .append(context.offset).append(defaultMaskParam).append(");\n");
        }
        builder.append(indent).append("  }\n");
        builder.append(indent).append("  public final void set").append(titleCase)
                .append("(").append(context.readerType).append(" value) {\n");
        builder.append(context.unionDiscrim.set);
        if (context.rawType == Schema.Type.Which.ENUM) {
            builder.append(indent).append("    _setShortField(").append(context.offset)
                    .append(", (short)value.ordinal()").append(defaultMaskParam).append(");\n");
        } else if (context.rawType != Schema.Type.Which.VOID) {
            builder.append(indent).append("    _set").append(toTitleCase(context.builderType))
                    .append("Field(").append(context.offset).append(", value")
                    .append(defaultMaskParam).append(");\n");
        }
        builder.append(indent).append("  }\n\n");
        return new FieldText(reader.toString(), builder.toString());
    }

    private FieldText makeAnyPointerFieldText(final FieldContext context) {
        final StringBuilder reader = new StringBuilder();
        final StringBuilder builder = new StringBuilder();
        final String titleCase = context.titleCase;
        final String indent = spaces(context.indent);
        final String factoryArg = makeFactoryArg(context.fieldType);
        reader.append(context.unionDiscrim.readerIsDef);
        reader.append(indent).append("  public boolean has").append(titleCase).append("() {\n");
        reader.append(context.unionDiscrim.has);
        reader.append(indent).append("    return !_pointerFieldIsNull(")
                .append(context.offset).append(");\n");
        reader.append(indent).append("  }\n\n");
        reader.append(indent).append("  public ").append(context.readerType)
                .append(" get").append(titleCase).append("() {\n");
        reader.append(context.unionDiscrim.check);
        reader.append(indent).append("    return _getPointerField(")
                .append(factoryArg).append(", ").append(context.offset).append(");\n");
        reader.append(indent).append("  }\n\n");

        builder.append(context.unionDiscrim.builderIsDef);
        builder.append(indent).append("  public final boolean has").append(titleCase).append("() {\n");
        builder.append(indent).append("    return !_pointerFieldIsNull(")
                .append(context.offset).append(");\n");
        builder.append(indent).append("  }\n\n");
        builder.append(indent).append("  public ").append(context.builderType)
                .append(" get").append(titleCase).append("() {\n");
        builder.append(context.unionDiscrim.check);
        builder.append(indent).append("    return _getPointerField(")
                .append(factoryArg).append(", ").append(context.offset).append(");\n");
        builder.append(indent).append("  }\n\n");
        builder.append(indent).append("  public ").append(context.builderType)
                .append(" init").append(titleCase).append("() {\n");
        builder.append(context.unionDiscrim.set);
        builder.append(indent).append("    return _initPointerField(")
                .append(factoryArg).append(", ").append(context.offset).append(", 0);\n");
        builder.append(indent).append("  }\n\n");
        builder.append(indent).append("  public ").append(context.builderType)
                .append(" init").append(titleCase).append("(int size) {\n");
        builder.append(context.unionDiscrim.set);
        builder.append(indent).append("    return _initPointerField(")
                .append(factoryArg).append(", ").append(context.offset).append(", size);\n");
        builder.append(indent).append("  }\n\n");
        if (context.fieldType.isBrandParameter()) {
            builder.append(indent).append("  public <").append(context.readerType)
                    .append("> void set").append(titleCase)
                    .append("(org.capnproto.SetPointerBuilder<").append(context.builderType)
                    .append(",").append(context.readerType).append("> factory,")
                    .append(context.readerType).append(" value) {\n");
            builder.append(context.unionDiscrim.set);
            builder.append(indent).append("    _setPointerField(factory, ")
                    .append(context.offset).append(", value);\n");
            builder.append(indent).append("  }\n");
        }
        builder.append("\n");
        return new FieldText(reader.toString(), builder.toString());
    }

    private FieldText makeStructFieldText(final FieldContext context) {
        final StringBuilder reader = new StringBuilder();
        final StringBuilder builder = new StringBuilder();
        final String titleCase = context.titleCase;
        final String indent = spaces(context.indent);
        final String defaultParams = context.defaultStructParams();
        final List<String> typeParamVec = getTypeParameters(context.containingStruct);
        final String factoryArg = makeFactoryArg(context.fieldType);
        reader.append(context.unionDiscrim.readerIsDef);
        reader.append(indent).append("  public boolean has").append(titleCase).append("() {\n");
        reader.append(indent).append("    return !_pointerFieldIsNull(")
                .append(context.offset).append(");\n");
        reader.append(indent).append("  }\n\n");
        reader.append(indent).append("  public ").append(context.readerType)
                .append(" get").append(titleCase).append("() {\n");
        reader.append(context.unionDiscrim.check);
        reader.append(indent).append("    return _getPointerField(")
                .append(factoryArg).append(",").append(context.offset).append(",")
                .append(defaultParams).append(");\n");
        reader.append(indent).append("  }\n\n");

        builder.append(context.unionDiscrim.builderIsDef);
        builder.append(indent).append("  public final ").append(context.builderType)
                .append(" get").append(titleCase).append("() {\n");
        builder.append(context.unionDiscrim.check);
        builder.append(indent).append("    return _getPointerField(")
                .append(factoryArg).append(", ").append(context.offset).append(", ")
                .append(defaultParams).append(");\n");
        builder.append(indent).append("  }\n\n");
        if (context.fieldType.schema.proto.getIsGeneric()) {
            builder.append(indent).append("  public final ");
            appendTypeParams(builder, typeParamVec, "_Reader");
            builder.append("void set").append(titleCase)
                    .append("(org.capnproto.SetPointerBuilder<").append(context.builderType)
                    .append(", ").append(context.readerType).append("> factory, ")
                    .append(context.readerType).append(" value) {\n");
            builder.append(context.unionDiscrim.set);
            builder.append(indent).append("    _setPointerField(factory, ")
                    .append(context.offset).append(", value);\n");
            builder.append(indent).append("  }\n");
        } else {
            builder.append(indent).append("  public final void set").append(titleCase)
                    .append("(").append(context.readerType).append(" value) {\n");
            builder.append(context.unionDiscrim.set);
            builder.append(indent).append("    _setPointerField(")
                    .append(factoryArg).append(",").append(context.offset).append(", value);\n");
            builder.append(indent).append("  }\n");
        }
        builder.append(indent).append("  public final ").append(context.builderType)
                .append(" init").append(titleCase).append("() {\n");
        builder.append(context.unionDiscrim.set);
        builder.append(indent).append("    return _initPointerField(")
                .append(factoryArg).append(",").append(context.offset).append(", 0);\n");
        builder.append(indent).append("  }\n\n");
        return new FieldText(reader.toString(), builder.toString());
    }

    private FieldText makeBlobFieldText(final FieldContext context) {
        final StringBuilder reader = new StringBuilder();
        final StringBuilder builder = new StringBuilder();
        final String titleCase = context.titleCase;
        final String indent = spaces(context.indent);
        final String defaultParams = context.defaultBlobParams();
        final String blobKind = context.rawType == Schema.Type.Which.TEXT ? "Text" : "Data";
        final String setterInputType =
                context.rawType == Schema.Type.Which.TEXT ? "String" : "byte []";
        final String factory = "org.capnproto." + blobKind + ".factory";
        reader.append(context.unionDiscrim.readerIsDef);
        reader.append(indent).append("  public boolean has").append(titleCase).append("() {\n");
        reader.append(context.unionDiscrim.has);
        reader.append(indent).append("    return !_pointerFieldIsNull(")
                .append(context.offset).append(");\n");
        reader.append(indent).append("  }\n\n");
        reader.append(indent).append("  public ").append(context.readerType)
                .append(" get").append(titleCase).append("() {\n");
        reader.append(indent).append("    return _getPointerField(").append(factory)
                .append(", ").append(context.offset).append(", ").append(defaultParams).append(");\n");
        reader.append(indent).append("  }\n\n");

        builder.append(context.unionDiscrim.builderIsDef);
        builder.append(indent).append("  public final boolean has").append(titleCase).append("() {\n");
        builder.append(context.unionDiscrim.has);
        builder.append(indent).append("    return !_pointerFieldIsNull(")
                .append(context.offset).append(");\n");
        builder.append(indent).append("  }\n");
        builder.append(indent).append("  public final ").append(context.builderType)
                .append(" get").append(titleCase).append("() {\n");
        builder.append(indent).append("    return _getPointerField(").append(factory)
                .append(", ").append(context.offset).append(", ").append(defaultParams).append(");\n");
        builder.append(indent).append("  }\n");
        builder.append(indent).append("  public final void set").append(titleCase)
                .append("(").append(context.readerType).append(" value) {\n");
        builder.append(context.unionDiscrim.set);
        builder.append(indent).append("    _setPointerField(").append(factory)
                .append(", ").append(context.offset).append(", value);\n");
        builder.append(indent).append("  }\n");
        builder.append(indent).append("  public final void set").append(titleCase)
                .append("(").append(setterInputType).append(" value) {\n");
        builder.append(context.unionDiscrim.set);
        builder.append(indent).append("    _setPointerField(").append(factory)
                .append(", ").append(context.offset).append(", new ").append(context.readerType)
                .append("(value));\n");
        builder.append(indent).append("  }\n\n");
        builder.append(indent).append("  public final ").append(context.builderType)
                .append(" init").append(titleCase).append("(int size) {\n");
        builder.append(context.unionDiscrim.set);
        builder.append(indent).append("    return _initPointerField(").append(factory)
                .append(", ").append(context.offset).append(", size);\n");
        builder.append(indent).append("  }\n\n");
        return new FieldText(reader.toString(), builder.toString());
    }

    private FieldText makeListFieldText(final FieldContext context) {
        final StringBuilder reader = new StringBuilder();
        final StringBuilder builder = new StringBuilder();
        final String titleCase = context.titleCase;
        final String indent = spaces(context.indent);
        final String defaultParams = context.defaultStructParams();
        final List<String> typeParamVec = getTypeParameters(context.containingStruct);
        final String listFactory = makeFactoryArg(context.fieldType);
        final boolean isGeneric = isGenericListElement(context.fieldType);
        reader.append(context.unionDiscrim.readerIsDef);
        reader.append(indent).append("  public final boolean has").append(titleCase).append("() {\n");
        reader.append(indent).append("    return !_pointerFieldIsNull(")
                .append(context.offset).append(");\n");
        reader.append(indent).append("  }\n\n");
        if (isGeneric) {
            reader.append(indent).append("  public final ");
            appendTypeParams(reader, typeParamVec, "_Builder");
            reader.append(context.readerType).append(" get").append(titleCase)
                    .append("( org.capnproto.ListFactory<").append(context.builderType)
                    .append(", ").append(context.readerType).append("> factory) {\n");
            reader.append(indent).append("    return _getPointerField(factory,")
                    .append(context.offset).append(");\n");
            reader.append(indent).append("  }\n");
        } else {
            reader.append(indent).append("  public final ").append(context.readerType)
                    .append(" get").append(titleCase).append("() {\n");
            reader.append(indent).append("    return _getPointerField(")
                    .append(listFactory).append(", ").append(context.offset).append(", ")
                    .append(defaultParams).append(");\n");
            reader.append(indent).append("  }\n");
        }
        reader.append("\n");

        builder.append(context.unionDiscrim.builderIsDef);
        builder.append(indent).append("  public final boolean has").append(titleCase).append("() {\n");
        builder.append(indent).append("    return !_pointerFieldIsNull(")
                .append(context.offset).append(");\n");
        builder.append(indent).append("  }\n\n");
        if (isGeneric) {
            builder.append(indent).append("  public final ");
            appendTypeParams(builder, typeParamVec, "_Reader");
            builder.append(context.builderType).append(" get").append(titleCase)
                    .append("( org.capnproto.ListFactory<").append(context.builderType)
                    .append(", ").append(context.readerType).append("> factory) {\n");
            builder.append(indent).append("    return _getPointerField(factory,")
                    .append(context.offset).append(");\n");
            builder.append(indent).append("  }\n");
        } else {
            builder.append(indent).append("  public final ").append(context.builderType)
                    .append(" get").append(titleCase).append("() {\n");
            builder.append(indent).append("    return _getPointerField(")
                    .append(listFactory).append(", ").append(context.offset).append(", ")
                    .append(defaultParams).append(");\n");
            builder.append(indent).append("  }\n");
        }
        builder.append("\n");
        if (isGeneric) {
            builder.append(indent).append("  public final ");
            appendTypeParams(builder, typeParamVec, "_Reader");
            builder.append("void set").append(titleCase)
                    .append("(org.capnproto.SetPointerBuilder<").append(context.builderType)
                    .append(", ").append(context.readerType).append("> factory, ")
                    .append(context.readerType).append(" value) {\n");
            builder.append(context.unionDiscrim.set);
            builder.append(indent).append("    _setPointerField(factory, ")
                    .append(context.offset).append(", value);\n");
            builder.append(indent).append("  }\n");
        } else {
            builder.append(indent).append("  public final void set").append(titleCase)
                    .append("(").append(context.readerType).append(" value) {\n");
            builder.append(context.unionDiscrim.set);
            builder.append(indent).append("    _setPointerField(")
                    .append(listFactory).append(", ").append(context.offset).append(", value);\n");
            builder.append(indent).append("  }\n");
        }
        builder.append("\n");
        if (isGeneric) {
            builder.append(indent).append("  public final ");
            appendTypeParams(builder, typeParamVec, "_Reader");
            builder.append(context.builderType).append(" init").append(titleCase)
                    .append("( org.capnproto.ListFactory<").append(context.builderType)
                    .append(", ").append(context.readerType).append("> factory, int size) {\n");
            builder.append(context.unionDiscrim.set);
            builder.append(indent).append("    return _initPointerField(factory, ")
                    .append(context.offset).append(", size);\n");
            builder.append(indent).append("  }\n");
        } else {
            builder.append(indent).append("  public final ").append(context.builderType)
                    .append(" init").append(titleCase).append("(int size) {\n");
            builder.append(context.unionDiscrim.set);
            builder.append(indent).append("    return _initPointerField(")
                    .append(listFactory).append(", ").append(context.offset).append(", size);\n");
            builder.append(indent).append("  }\n");
        }
        builder.append("\n");
        return new FieldText(reader.toString(), builder.toString());
    }

    private static boolean isGenericListElement(final TypeRef fieldType) {
        TypeRef type = fieldType;
        while (type.kind == TypeRef.Kind.LIST) {
            type = type.elementType();
        }
        return type.kind == TypeRef.Kind.STRUCT && type.schema.proto.getIsGeneric();
    }

    private static void appendTypeParams(final StringBuilder sb, final List<String> typeParamVec,
                                         final String suffix) {
        if (typeParamVec.isEmpty()) return;
        sb.append("<");
        for (int i = 0; i < typeParamVec.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(typeParamVec.get(i)).append(suffix);
        }
        sb.append("> ");
    }

    private String makeWhich(final SchemaRef schema, final int indent) {
        final Schema.Node.Struct.Reader structProto = schema.proto.getStruct();
        if (structProto.getDiscriminantCount() == 0) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        sb.append(spaces(indent)).append("public Which which() {\n");
        sb.append(spaces(indent + 1)).append("switch(_getShortField(")
                .append(structProto.getDiscriminantOffset()).append(")) {\n");
        for (final Schema.Field.Reader f : structProto.getFields()) {
            if (f.getDiscriminantValue() != Schema.Field.NO_DISCRIMINANT) {
                sb.append(spaces(indent + 2)).append("case ").append(f.getDiscriminantValue())
                        .append(" : return Which.").append(toUpperCase(f.getName().toString()))
                        .append(";\n");
            }
        }
        sb.append(spaces(indent + 2)).append("default: return Which._NOT_IN_SCHEMA;\n");
        sb.append(spaces(indent + 1)).append("}\n");
        sb.append(spaces(indent)).append("}\n");
        return sb.toString();
    }

    private String makeStructText(final String scope, final String name,
                                  final SchemaRef schema,
                                  final List<String> nestedTypeDecls, final int indent) {
        final Schema.Node.Reader proto = schema.proto;
        final String fullName = scope + name;
        final String subScope = fullName + ".";
        final Schema.Node.Struct.Reader structNode = proto.getStruct();
        final List<FieldText> fieldTexts = new ArrayList<>();
        int fieldIndex = 0;
        for (final Schema.Field.Reader f : structNode.getFields()) {
            fieldTexts.add(makeFieldText(subScope, schema, f, fieldIndex++, indent + 1));
        }

        final List<String> typeParamVec = getTypeParameters(schema);
        final boolean hasTypeParams = !typeParamVec.isEmpty();

        String builderTypeParams = "";
        String readerTypeParams = "";
        String factoryTypeParams = "";
        if (hasTypeParams) {
            final StringBuilder b = new StringBuilder();
            final StringBuilder r = new StringBuilder();
            final StringBuilder f = new StringBuilder();
            b.append("<");
            r.append("<");
            f.append("<");
            for (int i = 0; i < typeParamVec.size(); i++) {
                final String p = typeParamVec.get(i);
                if (i > 0) {
                    b.append(", ");
                    r.append(", ");
                    f.append(", ");
                }
                b.append(p).append("_Builder");
                r.append(p).append("_Reader");
                f.append(p).append("_Builder, ").append(p).append("_Reader");
            }
            b.append(">");
            r.append(">");
            f.append(">");
            builderTypeParams = b.toString();
            readerTypeParams = r.toString();
            factoryTypeParams = f.toString();
        }

        final StringBuilder factoryArgs = new StringBuilder();
        final StringBuilder factoryMembers = new StringBuilder();
        for (int i = 0; i < typeParamVec.size(); i++) {
            final String p = typeParamVec.get(i);
            if (i > 0) factoryArgs.append(", ");
            factoryArgs.append("org.capnproto.PointerFactory<").append(p)
                    .append("_Builder, ").append(p).append("_Reader> ").append(p).append("_Factory");
            factoryMembers.append(spaces(indent)).append("    final org.capnproto.PointerFactory<")
                    .append(p).append("_Builder, ").append(p).append("_Reader> ").append(p)
                    .append("_Factory;\n");
        }

        final StringBuilder outer = new StringBuilder();
        outer.append(spaces(indent)).append("public static class ").append(name).append(" {\n");
        outer.append(spaces(indent)).append("  public static final org.capnproto.StructSize STRUCT_SIZE =")
                .append(" new org.capnproto.StructSize((short)").append(structNode.getDataWordCount())
                .append(",(short)").append(structNode.getPointerCount()).append(");\n");

        outer.append(spaces(indent)).append("  public static final class Factory").append(factoryTypeParams)
                .append(" extends org.capnproto.StructFactory<Builder").append(builderTypeParams)
                .append(", Reader").append(readerTypeParams).append("> {\n");
        outer.append(factoryMembers);
        outer.append(spaces(indent)).append("    public Factory(").append(factoryArgs).append(") {\n");
        for (final String p : typeParamVec) {
            outer.append(spaces(indent)).append("      this.").append(p).append("_Factory = ")
                    .append(p).append("_Factory;\n");
        }
        outer.append(spaces(indent)).append("    }\n");
        outer.append(spaces(indent))
                .append("    public final Reader").append(readerTypeParams)
                .append(" constructReader(org.capnproto.SegmentReader segment, int data,")
                .append("int pointers, int dataSize, short pointerCount, int nestingLimit) {\n");
        outer.append(spaces(indent)).append("      return new Reader").append(readerTypeParams).append("(");
        for (final String p : typeParamVec) {
            outer.append(p).append("_Factory, ");
        }
        outer.append("segment,data,pointers,dataSize,pointerCount,nestingLimit);\n");
        outer.append(spaces(indent)).append("    }\n");
        outer.append(spaces(indent)).append("    public final Builder").append(builderTypeParams)
                .append(" constructBuilder(org.capnproto.SegmentBuilder segment, int data,")
                .append("int pointers, int dataSize, short pointerCount) {\n");
        outer.append(spaces(indent)).append("      return new Builder").append(builderTypeParams).append("(");
        for (final String p : typeParamVec) {
            outer.append(p).append("_Factory, ");
        }
        outer.append("segment, data, pointers, dataSize, pointerCount);\n");
        outer.append(spaces(indent)).append("    }\n");
        outer.append(spaces(indent)).append("    public final org.capnproto.StructSize structSize() {\n");
        outer.append(spaces(indent)).append("      return ").append(fullName).append(".STRUCT_SIZE;\n");
        outer.append(spaces(indent)).append("    }\n");
        outer.append(spaces(indent)).append("    public final Reader").append(readerTypeParams)
                .append(" asReader(Builder").append(builderTypeParams).append(" builder) {\n");
        outer.append(spaces(indent)).append("      return builder.asReader(")
                .append(hasTypeParams ? "this" : "").append(");\n");
        outer.append(spaces(indent)).append("    }\n");
        outer.append(spaces(indent)).append("  }\n");

        if (hasTypeParams) {
            outer.append(spaces(indent)).append("  public static final ").append(factoryTypeParams)
                    .append("Factory").append(factoryTypeParams).append("\n");
            outer.append(spaces(indent)).append("    newFactory(").append(factoryArgs).append("){\n");
            outer.append(spaces(indent)).append("   return new Factory").append(factoryTypeParams)
                    .append("(");
            for (int i = 0; i < typeParamVec.size(); i++) {
                if (i > 0) outer.append(", ");
                outer.append(typeParamVec.get(i)).append("_Factory");
            }
            outer.append(");\n");
            outer.append(spaces(indent)).append("  }\n");
        } else {
            outer.append(spaces(indent)).append("  public static final Factory factory = new Factory();\n");
            outer.append(spaces(indent)).append("  public static final org.capnproto.StructList.Factory<Builder,Reader> listFactory =\n");
            outer.append(spaces(indent)).append("    new org.capnproto.StructList.Factory<Builder, Reader>(factory);\n");
        }

        // Builder
        outer.append(spaces(indent + 1)).append("public static final class Builder")
                .append(builderTypeParams).append(" extends org.capnproto.StructBuilder {\n");
        for (final String p : typeParamVec) {
            outer.append(spaces(indent)).append("    final org.capnproto.PointerFactory<")
                    .append(p).append("_Builder, ?> ").append(p).append("_Factory;\n");
        }
        outer.append(spaces(indent + 1)).append("  Builder(");
        for (final String p : typeParamVec) {
            outer.append("org.capnproto.PointerFactory<").append(p).append("_Builder, ?> ")
                    .append(p).append("_Factory,");
        }
        outer.append("org.capnproto.SegmentBuilder segment, int data, int pointers,")
                .append("int dataSize, short pointerCount){\n");
        outer.append(spaces(indent + 1)).append("    super(segment, data, pointers, dataSize, pointerCount);\n");
        for (final String p : typeParamVec) {
            outer.append(spaces(indent)).append("      this.").append(p).append("_Factory = ")
                    .append(p).append("_Factory;\n");
        }
        outer.append(spaces(indent + 1)).append("  }\n");
        outer.append(makeWhich(schema, indent + 2));
        outer.append(spaces(indent + 1)).append("  public final ").append(readerTypeParams)
                .append("Reader").append(readerTypeParams).append(" asReader(");
        if (hasTypeParams) {
            outer.append(name).append(".Factory").append(factoryTypeParams).append(" factory");
        }
        outer.append(") {\n");
        outer.append(spaces(indent + 1)).append("    return new Reader").append(readerTypeParams)
                .append("(");
        for (final String p : typeParamVec) {
            outer.append("factory.").append(p).append("_Factory, ");
        }
        outer.append("segment, data, pointers, dataSize, pointerCount, 0x7fffffff);\n");
        outer.append(spaces(indent + 1)).append("  }\n");
        for (final FieldText fieldText : fieldTexts) {
            outer.append(fieldText.builderMethodDecls);
        }
        outer.append(spaces(indent + 1)).append("}\n\n");

        // Reader
        outer.append(spaces(indent + 1)).append("public static final class Reader")
                .append(readerTypeParams).append(" extends org.capnproto.StructReader {\n");
        for (final String p : typeParamVec) {
            outer.append(spaces(indent)).append("    final org.capnproto.PointerFactory<?,")
                    .append(p).append("_Reader> ").append(p).append("_Factory;\n");
        }
        outer.append(spaces(indent + 1)).append("  Reader(");
        for (final String p : typeParamVec) {
            outer.append("org.capnproto.PointerFactory<?,").append(p).append("_Reader> ")
                    .append(p).append("_Factory,");
        }
        outer.append("org.capnproto.SegmentReader segment, int data, int pointers,")
                .append("int dataSize, short pointerCount, int nestingLimit){\n");
        outer.append(spaces(indent + 1)).append("    super(segment, data, pointers, dataSize, pointerCount, nestingLimit);\n");
        for (final String p : typeParamVec) {
            outer.append(spaces(indent)).append("      this.").append(p).append("_Factory = ")
                    .append(p).append("_Factory;\n");
        }
        outer.append(spaces(indent + 1)).append("  }\n\n");
        outer.append(makeWhich(schema, indent + 2));
        for (final FieldText fieldText : fieldTexts) {
            outer.append(fieldText.readerMethodDecls);
        }
        outer.append(spaces(indent + 1)).append("}\n\n");

        if (structNode.getDiscriminantCount() != 0) {
            outer.append(spaces(indent)).append("  public enum Which {\n");
            for (final Schema.Field.Reader f : structNode.getFields()) {
                if (f.getDiscriminantValue() != Schema.Field.NO_DISCRIMINANT) {
                    outer.append(spaces(indent)).append("    ")
                            .append(toUpperCase(f.getName().toString())).append(",\n");
                }
            }
            outer.append(spaces(indent)).append("    _NOT_IN_SCHEMA,\n");
            outer.append(spaces(indent)).append("  }\n");
        }
        for (final String nestedTypeDecl : nestedTypeDecls) {
            outer.append(nestedTypeDecl);
        }
        outer.append(spaces(indent)).append("}\n\n\n");
        return outer.toString();
    }

    private String makeConstText(final String name, final SchemaRef schema, final int indent) {
        final Schema.Node.Const.Reader constProto = schema.proto.getConst();
        final Schema.Type.Reader typeProto = constProto.getType();
        final TypeRef type = interpretType(schema, typeProto);
        final String typeName = typeName(type, "Reader");
        final String upperCase = toUpperCase(name);
        final String hexId = Long.toHexString(schema.id);
        switch (typeProto.which()) {
            case VOID:
            case BOOL:
            case INT8:
            case INT16:
            case INT32:
            case INT64:
            case UINT8:
            case UINT16:
            case UINT32:
            case UINT64:
            case FLOAT32:
            case FLOAT64:
            case ENUM:
                return spaces(indent) + "public static final " + typeName + " "
                        + upperCase + " = " + literalValue(type, constProto.getValue()) + ";\n";
            case TEXT:
                return spaces(indent) + "public static final org.capnproto.Text.Reader "
                        + upperCase + " = new org.capnproto.Text.Reader(Schemas.b_"
                        + hexId + ".buffer, " + constValueOffset(schema.id)
                        + ", " + constProto.getValue().getText().size() + ");\n";
            case DATA:
                return spaces(indent) + "public static final org.capnproto.Data.Reader "
                        + upperCase + " = new org.capnproto.Data.Reader(Schemas.b_"
                        + hexId + ".buffer, " + constValueOffset(schema.id)
                        + ", " + constProto.getValue().getData().size() + ");\n";
            case STRUCT:
                return spaces(indent) + "public static final " + typeName + " " + upperCase
                        + " =\n" + spaces(indent) + "  "
                        + "new org.capnproto.AnyPointer.Reader(Schemas.b_"
                        + hexId + "," + constValueOffset(schema.id)
                        + ",0x7fffffff).getAs(" + makeFactoryArg(type) + ");\n";
            case LIST:
                return spaces(indent) + "public static final " + typeName + " " + upperCase
                        + " =\n" + spaces(indent) + " ("
                        + "new org.capnproto.AnyPointer.Reader(Schemas.b_"
                        + hexId + "," + constValueOffset(schema.id)
                        + ",0x7fffffff).getAs(" + makeFactoryArg(type) + "));\n";
            case ANY_POINTER:
            case INTERFACE:
                return "";
            default:
                throw new GeneratorException("unreachable");
        }
    }

    private EncodedNode encodedNode(final long nodeId) {
        EncodedNode cached = encodedNodes.get(nodeId);
        if (cached != null) {
            return cached;
        }
        final Schema.Node.Reader original = node(nodeId);
        int firstSegmentWords = 1024;
        while (true) {
            final MessageBuilder builder = new MessageBuilder(firstSegmentWords);
            builder.setRoot(Schema.Node.factory, original);
            final ByteBuffer[] segments = builder.getSegmentsForOutput();
            if (segments.length == 1) {
                final ByteBuffer segment = segments[0];
                final int byteCount = segment.limit();
                final byte[] bytes = new byte[byteCount];
                final ByteBuffer dup = segment.duplicate();
                dup.position(0);
                dup.limit(byteCount);
                dup.order(ByteOrder.LITTLE_ENDIAN);
                dup.get(bytes);
                final ByteBuffer readOnly = ByteBuffer.wrap(bytes).asReadOnlyBuffer();
                readOnly.order(ByteOrder.LITTLE_ENDIAN);
                final SegmentReader segmentReader = new SegmentReader(readOnly,
                        new ReaderArena(new ByteBuffer[0], 0x7fffffffffffffffL));
                final Schema.Node.Reader copied =
                        new AnyPointer.Reader(segmentReader, 0, 0x7fffffff).getAs(Schema.Node.factory);
                final EncodedNode result = new EncodedNode(bytes, copied);
                encodedNodes.put(nodeId, result);
                return result;
            }
            int totalWords = 0;
            for (final ByteBuffer segment : segments) {
                totalWords += segment.limit() / 8;
            }
            firstSegmentWords = Math.max(firstSegmentWords * 2, totalWords + 1);
        }
    }

    private NodeText makeNodeText(final String scope, final String name,
                                  final SchemaRef schema, final int indent) {
        final Schema.Node.Reader proto = schema.proto;
        final String fullName = scope + name;
        final String subScope = fullName + ".";
        final String hexId = Long.toHexString(proto.getId());

        final List<NodeText> nestedTexts = new ArrayList<>();
        for (final Schema.Node.NestedNode.Reader nested : proto.getNestedNodes()) {
            nestedTexts.add(makeNodeText(subScope, nested.getName().toString(),
                    unboundSchema(nested.getId()), indent + 1));
        }
        if (proto.isStruct()) {
            for (final Schema.Field.Reader field : proto.getStruct().getFields()) {
                if (field.isGroup()) {
                    nestedTexts.add(makeNodeText(subScope, toTitleCase(field.getName().toString()),
                            unboundSchema(field.getGroup().getTypeId()), indent + 1));
                }
            }
        } else if (proto.isInterface()) {
            throw new GeneratorException("interfaces not implemented");
        }

        final String schemaLiteral = schemaLiteral(encodedNode(schema.id).bytes);
        final String schemaDef = "public static final org.capnproto.SegmentReader b_" + hexId + " =\n"
                + "   org.capnproto.GeneratedClassSupport.decodeRawBytes(\n"
                + "   " + schemaLiteral + " \"\""
                + ");\n";

        final List<String> nestedTypeDecls = new ArrayList<>();
        final StringBuilder nestedSchemas = new StringBuilder();
        for (final NodeText nested : nestedTexts) {
            nestedTypeDecls.add(nested.outerTypeDef);
            nestedSchemas.append(nested.capnpSchemaDefs);
        }

        final String outerTypeDef = makeNodeTextWithoutNested(scope, name, schema,
                nestedTypeDecls, indent);
        return new NodeText(outerTypeDef, schemaDef + nestedSchemas);
    }

    private static String schemaLiteral(final byte[] bytes) {
        final StringBuilder sb = new StringBuilder();
        final int wordCount = bytes.length / 8;
        for (int w = 0; w < wordCount; w++) {
            if (w > 0) {
                sb.append("\n   ");
            }
            sb.append("\"");
            for (int i = 0; i < 8; i++) {
                final int b = bytes[w * 8 + i] & 0xff;
                switch (b) {
                    case 0x0a:
                        sb.append("\\n");
                        break;
                    case 0x0d:
                        sb.append("\\r");
                        break;
                    case 0x22:
                        sb.append("\\\"");
                        break;
                    case 0x5c:
                        sb.append("\\\\");
                        break;
                    default:
                        sb.append(String.format("\\u%04x", b));
                        break;
                }
            }
            sb.append("\" +");
        }
        return sb.toString();
    }

    private String makeNodeTextWithoutNested(final String scope, final String name,
                                             final SchemaRef schema,
                                             final List<String> nestedTypeDecls,
                                             final int indent) {
        final Schema.Node.Reader proto = schema.proto;
        switch (proto.which()) {
            case FILE:
                throw new GeneratorException("This method shouldn't be called on file nodes.");
            case STRUCT:
                return makeStructText(scope, name, schema, nestedTypeDecls, indent);
            case ENUM: {
                final Schema.Node.Enum.Reader enumProto = proto.getEnum();
                final StringBuilder sb = new StringBuilder();
                sb.append(spaces(indent)).append("public enum ").append(name).append(" {\n");
                for (final Schema.Enumerant.Reader enumerant : enumProto.getEnumerants()) {
                    sb.append(spaces(indent)).append("  ")
                            .append(toUpperCase(enumerant.getName().toString())).append(",\n");
                }
                sb.append(spaces(indent)).append("  _NOT_IN_SCHEMA,\n");
                sb.append(spaces(indent)).append("}\n\n");
                return sb.toString();
            }
            case INTERFACE:
                throw new GeneratorException("unimplemented");
            case CONST:
                return makeConstText(name, schema, indent);
            case ANNOTATION:
                return "";
            default:
                throw new GeneratorException("unreachable");
        }
    }

    private FileText makeFileText(final SchemaRef schema) {
        final Schema.Node.Reader node = schema.proto;
        final String displayName = node.getDisplayName().toString();
        final String packageName = annotationText(node, PACKAGE_ANNOTATION_ID);
        final String outerClassname = annotationText(node, OUTER_CLASSNAME_ANNOTATION_ID);
        if (packageName == null || packageName.isEmpty()) {
            throw new GeneratorException(displayName + ": no Java package name found. See java.capnp.");
        }
        if (outerClassname == null || outerClassname.isEmpty()) {
            throw new GeneratorException(displayName + ": no Java outer classname found. See java.capnp.");
        }

        final List<NodeText> nodeTexts = new ArrayList<>();
        for (final Schema.Node.NestedNode.Reader nested : node.getNestedNodes()) {
            nodeTexts.add(makeNodeText("", nested.getName().toString(),
                    unboundSchema(nested.getId()), 1));
        }

        final StringBuilder sb = new StringBuilder();
        sb.append("// Generated by Cap'n Proto compiler, DO NOT EDIT\n");
        sb.append("// source: ").append(baseName(displayName)).append("\n\n");
        sb.append("package ").append(packageName).append(";\n\n");
        sb.append("public final class ").append(outerClassname).append(" {\n");
        for (final NodeText nt : nodeTexts) {
            sb.append(nt.outerTypeDef);
        }
        sb.append("\n");
        sb.append("public static final class Schemas {\n");
        for (final NodeText nt : nodeTexts) {
            sb.append(nt.capnpSchemaDefs);
        }
        sb.append("}\n");
        sb.append("}\n");
        sb.append("\n");
        return new FileText(outerClassname, sb.toString());
    }

    private static String baseName(final String path) {
        final int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /** Generate all requested files into the current working directory (the capnp plugin contract). */
    public void run() throws IOException {
        for (final Schema.CodeGeneratorRequest.RequestedFile.Reader requestedFile
                : request.getRequestedFiles()) {
            final SchemaRef schema = unboundSchema(requestedFile.getId());
            final FileText fileText = makeFileText(schema);
            final String filename = requestedFile.getFilename().toString();
            final int slash = filename.lastIndexOf('/');
            // Keep the schema's directory and replace only the file name with the outer class name.
            final String directory = slash >= 0 ? filename.substring(0, slash + 1) : "";
            final String outPath = directory + fileText.outerClassname + ".java";
            final Path path = Paths.get(outPath);
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, fileText.source, StandardCharsets.UTF_8);
        }
    }

    // Compatibility helper used by simple embedding callers.
    public static String generateFile(final Schema.CodeGeneratorRequest.Reader request,
                                      final long fileId) {
        final Generator generator = new Generator(request);
        return generator.makeFileText(generator.unboundSchema(fileId)).source;
    }

    public static final class GeneratorException extends RuntimeException {
        public GeneratorException(final String message) {
            super(message);
        }
    }
}
