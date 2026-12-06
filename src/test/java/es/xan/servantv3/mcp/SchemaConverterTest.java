package es.xan.servantv3.mcp;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SchemaConverterTest {

    public static class NumericPayload {
        public int page;
        public long count;
        public double ratio;
        public String name;
    }

    /**
     * The LLM tool-calling integration only accepts standard JSON Schema types
     * (string/integer/number/boolean/object/array); "int"/"long"/"double" aren't valid and make
     * every chatbot call fail as soon as any tool payload has a numeric field (see HNSearchRequest).
     */
    @Test
    public void convertClassToSchema_usesJsonSchemaNumericTypesNotJavaOnes() throws Exception {
        String schema = SchemaConverter.convertClassToSchema(NumericPayload.class);

        assertTrue(schema.contains("\"integer\""));
        assertTrue(schema.contains("\"number\""));
        assertFalse(schema.contains("\"int\""));
        assertFalse(schema.contains("\"long\""));
        assertFalse(schema.contains("\"double\""));
    }
}
