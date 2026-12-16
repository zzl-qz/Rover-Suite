package com.rover.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.rover.admin.client.ManageHttpClient;
import com.rover.admin.config.AdminProperties;
import com.rover.common.constants.ManageApiPaths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AdminObservabilityReaderTest {

    @Test
    void loadEventsSortsNewestFirstEvenWhenRingBufferStartsWithOldest() throws Exception {
        ManageHttpClient httpClient = mock(ManageHttpClient.class);
        AdminProperties props = new AdminProperties();
        Map<String, Object> oldest = Map.of("id", "oldest", "timestampMillis", 1000L);
        Map<String, Object> newest = Map.of("id", "newest", "timestampMillis", 3000L);
        Map<String, Object> middle = Map.of("id", "middle", "timestampMillis", "2000");
        Map<String, Object> missingTs = new HashMap<>();
        missingTs.put("id", "missing");
        missingTs.put("timestampMillis", null);

        when(httpClient.getList(props.getNameserverManageUrl(), ManageApiPaths.EVENTS))
                .thenReturn(List.of(oldest, newest, missingTs, middle));

        AdminObservabilityReader reader = new AdminObservabilityReader(httpClient, props);
        List<Map<String, Object>> result = reader.loadEvents();

        assertEquals(List.of("newest", "middle", "oldest", "missing"),
                result.stream().map(item -> String.valueOf(item.get("id"))).toList());
    }
}
