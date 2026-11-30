package carelog.carelog.customerevent.web.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

public record CustomerEventOccurRequest(String occurredAt, @JsonDeserialize(using = StrictRevisionDeserializer.class) Long expectedRevision) {
}
