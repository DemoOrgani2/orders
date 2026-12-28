package works.weave.socks.orders.values;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.util.Date;

/** One step an order has reached (PENDING, CONFIRMED, SHIPPED, DELIVERED or CANCELLED) and when. */
public class TrackingEvent {
    private final String status;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSZ", timezone = "UTC")
    private final Date at;

    public TrackingEvent(String status, Date at) {
        this.status = status;
        this.at = at;
    }

    public String getStatus() {
        return status;
    }

    public Date getAt() {
        return at;
    }

    @Override
    public String toString() {
        return status + "@" + at;
    }
}
