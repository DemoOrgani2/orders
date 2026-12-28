package works.weave.socks.orders.entities;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;

/** A customer's shop settings that follow them across devices: for now, the currency they shop in. */
@Document(collection = "customerPreferences")
public class CustomerPreference {
    @Id
    private String customerId;
    private String currency;
    private Date updatedAt;

    public CustomerPreference() {
    }

    public CustomerPreference(String customerId, String currency, Date updatedAt) {
        this.customerId = customerId;
        this.currency = currency;
        this.updatedAt = updatedAt;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public Date getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Date updatedAt) {
        this.updatedAt = updatedAt;
    }
}
