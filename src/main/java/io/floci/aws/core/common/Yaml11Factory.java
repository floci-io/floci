package io.floci.aws.core.common;

import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.io.IOContext;
import tools.jackson.core.util.BufferRecycler;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLFactoryBuilder;
import tools.jackson.dataformat.yaml.YAMLParser;
import tools.jackson.dataformat.yaml.YAMLReadFeature;

import java.io.CharArrayReader;
import java.io.InputStream;
import java.io.Reader;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A {@link YAMLFactory} that reads plain scalars by YAML 1.1's rules, as Jackson 2 did.
 *
 * <p>Jackson 3 reads YAML through SnakeYAML Engine with YAML 1.2's JSON schema: {@code yes}, {@code on},
 * {@code 0x10}, {@code 1_000}, {@code .5}, {@code ~} and an empty value are all strings there. Jackson 2 resolved
 * them by YAML 1.1 (booleans, numbers and nulls), and the documents Floci reads (CloudFormation templates,
 * CodeDeploy AppSpecs, buildspecs, SSM documents, the vendored catalogs) were written and tested against that.
 * Quoted and explicitly tagged scalars are read as Jackson 3 reads them, which is as Jackson 2 did.
 */
public final class Yaml11Factory extends YAMLFactory {

    private static final long serialVersionUID = 1L;

    // YAML 1.1 implicit types, as SnakeYAML's Resolver (the one Jackson 2 used) defines them.
    private static final Pattern BOOL =
            Pattern.compile("^(?:yes|Yes|YES|no|No|NO|true|True|TRUE|false|False|FALSE|on|On|ON|off|Off|OFF)$");
    private static final Pattern FLOAT = Pattern.compile("^("
            + "[-+]?(?:[0-9][0-9_]*)\\.[0-9_]*(?:[eE][-+]?[0-9]+)?"
            + "|[-+]?(?:[0-9][0-9_]*)(?:[eE][-+]?[0-9]+)"
            + "|[-+]?\\.[0-9_]+(?:[eE][-+]?[0-9]+)?"
            + "|[-+]?[0-9][0-9_]*(?::[0-5]?[0-9])+\\.[0-9_]*"
            + "|[-+]?\\.(?:inf|Inf|INF)|\\.(?:nan|NaN|NAN))$");
    private static final Pattern INT = Pattern.compile("^(?:[-+]?0b_*[0-1][0-1_]*"
            + "|[-+]?0_*[0-7][0-7_]*"
            + "|[-+]?(?:0|[1-9][0-9_]*)"
            + "|[-+]?0x_*[0-9a-fA-F][0-9a-fA-F_]*"
            + "|[-+]?[1-9][0-9_]*(?::[0-5]?[0-9])+)$");
    private static final Pattern NULL = Pattern.compile("^(?:~|null|Null|NULL| )$");

    private enum ScalarType { STRING, BOOLEAN, INTEGER, FLOAT, NULL }

    Yaml11Factory(Builder builder) {
        super(builder);
    }

    private Yaml11Factory(Yaml11Factory source) {
        super(source);
    }

    /** A builder of this factory, configured as a {@link YAMLFactory#builder()} is. */
    public static Builder yaml11Builder() {
        return new Builder();
    }

    @Override
    public Builder rebuild() {
        return new Builder(this);
    }

    @Override
    public Yaml11Factory copy() {
        return new Yaml11Factory(this);
    }

    @Override
    protected Object readResolve() {
        return new Yaml11Factory(this);
    }

    @Override
    protected YAMLParser _createParser(ObjectReadContext readCtxt, IOContext ioCtxt, InputStream in) {
        return new Parser(readCtxt, ioCtxt, _getBufferRecycler(), readCtxt.getStreamReadFeatures(_streamReadFeatures),
                readCtxt.getFormatReadFeatures(_formatReadFeatures), _loadSettings, _createReader(in, null, ioCtxt));
    }

    @Override
    protected YAMLParser _createParser(ObjectReadContext readCtxt, IOContext ioCtxt, Reader r) {
        return new Parser(readCtxt, ioCtxt, _getBufferRecycler(), readCtxt.getStreamReadFeatures(_streamReadFeatures),
                readCtxt.getFormatReadFeatures(_formatReadFeatures), _loadSettings, r);
    }

    @Override
    protected YAMLParser _createParser(ObjectReadContext readCtxt, IOContext ioCtxt, char[] data, int offset,
                                       int len, boolean recyclable) {
        return new Parser(readCtxt, ioCtxt, _getBufferRecycler(), readCtxt.getStreamReadFeatures(_streamReadFeatures),
                readCtxt.getFormatReadFeatures(_formatReadFeatures), _loadSettings,
                new CharArrayReader(data, offset, len));
    }

    @Override
    protected YAMLParser _createParser(ObjectReadContext readCtxt, IOContext ioCtxt, byte[] data, int offset,
                                       int len) {
        return new Parser(readCtxt, ioCtxt, _getBufferRecycler(), readCtxt.getStreamReadFeatures(_streamReadFeatures),
                readCtxt.getFormatReadFeatures(_formatReadFeatures), _loadSettings,
                _createReader(data, offset, len, null, ioCtxt));
    }

    /** YAML 1.1's implicit type of a plain scalar, by SnakeYAML's Resolver order and length limits. */
    static ScalarType resolve(String value) {
        if (value.isEmpty()) {
            return ScalarType.NULL;
        }
        char first = value.charAt(0);
        int length = value.length();
        if ("yYnNtTfFoO".indexOf(first) >= 0 && length <= 10 && BOOL.matcher(value).matches()) {
            return ScalarType.BOOLEAN;
        }
        if ("-+0123456789".indexOf(first) >= 0 && length <= 1024 && INT.matcher(value).matches()) {
            return ScalarType.INTEGER;
        }
        if ("-+0123456789.".indexOf(first) >= 0 && length <= 1024 && FLOAT.matcher(value).matches()) {
            return ScalarType.FLOAT;
        }
        if ("~nN".indexOf(first) >= 0 && length <= 10 && NULL.matcher(value).matches()) {
            return ScalarType.NULL;
        }
        return ScalarType.STRING;
    }

    /** The builder of a {@link Yaml11Factory}. */
    public static final class Builder extends YAMLFactoryBuilder {

        Builder() {
            super();
            // YAMLFactory.builder() starts with no read features; new YAMLFactory() and Jackson 2 read an
            // empty plain value as null.
            enable(YAMLReadFeature.EMPTY_STRING_AS_NULL);
        }

        Builder(Yaml11Factory base) {
            super(base);
        }

        @Override
        public Yaml11Factory build() {
            return new Yaml11Factory(this);
        }
    }

    private static final class Parser extends YAMLParser {

        Parser(ObjectReadContext readCtxt, IOContext ioCtxt, BufferRecycler br, int streamReadFeatures,
               int formatFeatures, LoadSettings loadSettings, Reader reader) {
            super(readCtxt, ioCtxt, br, streamReadFeatures, formatFeatures, loadSettings, reader);
        }

        @Override
        protected JsonToken _decodeScalar(ScalarEvent scalar) {
            String value = scalar.getValue();
            Optional<String> tag = scalar.getTag();
            boolean implicit = tag.isEmpty() || "!".equals(tag.get());
            if (!implicit || (!_cfgEmptyStringsToNull && value.isEmpty())) {
                return super._decodeScalar(scalar);
            }
            _textValue = value;
            _cleanedTextValue = null;
            ScalarType type = scalar.isPlain() ? resolve(value) : ScalarType.STRING;
            switch (type) {
                case INTEGER:
                    return _decodeNumberScalar(value, value.length());
                case FLOAT:
                    _numTypesValid = 0;
                    _cleanedTextValue = value.indexOf('_') < 0 ? value
                            : (value.startsWith("+") ? value.substring(1) : value).replace("_", "");
                    return JsonToken.VALUE_NUMBER_FLOAT;
                case BOOLEAN:
                    Boolean bool = _matchYAMLBoolean(value, value.length());
                    return bool == null ? JsonToken.VALUE_STRING : bool ? JsonToken.VALUE_TRUE : JsonToken.VALUE_FALSE;
                case NULL:
                    return JsonToken.VALUE_NULL;
                default:
                    return JsonToken.VALUE_STRING;
            }
        }

        /** Jackson 2's YAML booleans: {@code y}, {@code yes}, {@code on} and {@code true}, and their opposites. */
        @Override
        protected Boolean _matchYAMLBoolean(String value, int len) {
            switch (len) {
                case 1:
                    switch (value.charAt(0)) {
                        case 'y', 'Y':
                            return Boolean.TRUE;
                        case 'n', 'N':
                            return Boolean.FALSE;
                        default:
                            return null;
                    }
                case 2:
                    if ("no".equalsIgnoreCase(value)) {
                        return Boolean.FALSE;
                    }
                    return "on".equalsIgnoreCase(value) ? Boolean.TRUE : null;
                case 3:
                    if ("yes".equalsIgnoreCase(value)) {
                        return Boolean.TRUE;
                    }
                    return "off".equalsIgnoreCase(value) ? Boolean.FALSE : null;
                case 4:
                    return "true".equalsIgnoreCase(value) ? Boolean.TRUE : null;
                case 5:
                    return "false".equalsIgnoreCase(value) ? Boolean.FALSE : null;
                default:
                    return null;
            }
        }
    }
}
