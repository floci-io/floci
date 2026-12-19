package io.floci.aws.services.s3;

/** The body of a SelectObjectContent request, as S3 Select's tests send it. */
final class S3SelectRequests {

    private S3SelectRequests() {
    }

    /** A request running {@code expression}, with its input and output serializations given as their XML. */
    static String body(String expression, String inputSerialization, String outputSerialization) {
        return """
                <SelectObjectContentRequest>
                    <Expression>%s</Expression>
                    <ExpressionType>SQL</ExpressionType>
                    <InputSerialization>%s</InputSerialization>
                    <OutputSerialization>%s</OutputSerialization>
                </SelectObjectContentRequest>
                """.formatted(expression.replace("&", "&amp;").replace("<", "&lt;"), inputSerialization,
                outputSerialization);
    }
}
