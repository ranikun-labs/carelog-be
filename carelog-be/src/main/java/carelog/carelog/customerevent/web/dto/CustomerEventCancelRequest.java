package carelog.carelog.customerevent.web.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

public record CustomerEventCancelRequest(@JsonDeserialize(using = StrictRevisionDeserializer.class) Long expectedRevision) {
}
