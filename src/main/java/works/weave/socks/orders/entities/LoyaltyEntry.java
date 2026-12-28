package works.weave.socks.orders.entities;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;

/**
 * One movement of a customer's loyalty points. The id names what it is for, e.g. "earn:{orderId}",
 * "redeem:{paymentReference}", "return:{paymentReference}", "reverse:{orderId}", and entries are only ever
 * inserted: the database refuses a second entry with the same id, so each reward or redemption is applied once,
 * whoever retries it. The balance is the sum of a customer's entries.
 */
@Document(collection = "loyaltyLedger")
public class LoyaltyEntry {
    public static final String EARN = "EARN";
    public static final String REDEEM = "REDEEM";
    public static final String RETURN = "RETURN";
    public static final String REVERSE = "REVERSE";
    /** Added or taken away by an administrator ("adjust:{key}"). */
    public static final String ADJUST = "ADJUST";
    /** A balance expired after months without activity ("expire:{customerId}:{last activity}"). */
    public static final String EXPIRE = "EXPIRE";

    @Id
    private String id;
    @Indexed
    private String customerId;
    /** Signed: positive adds points, negative takes them. */
    private int points;
    private String type;
    /** The order id (earn, reverse), payment reference (redeem, return) or reason (adjust) the entry is for. */
    private String reference;
    private Date at;
    /** Administrators' internal note on an adjustment; never shown to the customer. */
    private String note;

    public LoyaltyEntry() {
    }

    public LoyaltyEntry(String id, String customerId, int points, String type, String reference, Date at) {
        this.id = id;
        this.customerId = customerId;
        this.points = points;
        this.type = type;
        this.reference = reference;
        this.at = at;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public int getPoints() {
        return points;
    }

    public void setPoints(int points) {
        this.points = points;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getReference() {
        return reference;
    }

    public void setReference(String reference) {
        this.reference = reference;
    }

    public Date getAt() {
        return at;
    }

    public void setAt(Date at) {
        this.at = at;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }
}
