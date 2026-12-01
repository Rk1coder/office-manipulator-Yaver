package com.officemanipulator.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SplitPagesTest {
    @Test void oneItemNamingManyPagesBecomesOneCopyEach() throws Exception {
        var mapper = new ObjectMapper();
        var items = DocumentEditService.splitPages(mapper.readTree("""
                [{"copyOf":"blocks/0/text","bullets":[],"rows":[],"changes":[
                  {"id":"blocks/0/text","text":"A"},{"id":"[blocks/1/text]","text":"B"},{"id":"blocks/1/rows/0/0","text":"C"}]}]"""));
        assertEquals(2, items.size());
        assertEquals("blocks/1", items.get(1).path("copyOf").asText());
        assertEquals(2, items.get(1).path("changes").size());
        var single = mapper.readTree("[{\"copyOf\":\"slide 2\",\"changes\":[{\"id\":\"slides/1/title\",\"text\":\"A\"}]}]");
        assertSame(single, DocumentEditService.splitPages(single));
    }
}
