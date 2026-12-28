package works.weave.socks.orders.values;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.util.Date;

/** A step a return request reached, and when. */
public class ReturnEvent {
    private String status;

    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSZ", timezone = "UTC")
    private Date at;

    public ReturnEvent() {
    }

    public ReturnEvent(String status, Date at) {
        this.status = status;
        this.at = at;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Date getAt() {
        return at;
    }

    public void setAt(Date at) {
        this.at = at;
    }
}
