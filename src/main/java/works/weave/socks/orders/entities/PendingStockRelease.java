package works.weave.socks.orders.entities;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;

/**
 * A stock reservation that must be given back to the catalogue but could not be yet (catalogue unreachable, or
 * a reservation whose outcome was unknown). Retried until the catalogue confirms; releasing is idempotent there.
 */
@Document
public class PendingStockRelease {
    @Id
    private String reference;

    private Date createdAt;

    /** Not retried before this time. */
    private Date notBefore;

    private int attempts;

    private String lastError;

    public PendingStockRelease() {
    }

    public PendingStockRelease(String reference, Date createdAt, Date notBefore) {
        this.reference = reference;
        this.createdAt = createdAt;
        this.notBefore = notBefore;
    }

    public String getReference() {
        return reference;
    }

    public Date getCreatedAt() {
        return createdAt;
    }

    public Date getNotBefore() {
        return notBefore;
    }

    public int getAttempts() {
        return attempts;
    }

    public String getLastError() {
        return lastError;
    }

    public void setReference(String reference) {
        this.reference = reference;
    }

    public void setCreatedAt(Date createdAt) {
        this.createdAt = createdAt;
    }

    public void setNotBefore(Date notBefore) {
        this.notBefore = notBefore;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
    }
}
