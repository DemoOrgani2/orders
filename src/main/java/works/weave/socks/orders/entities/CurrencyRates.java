package works.weave.socks.orders.entities;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;

/** The rates in force, as "EUR=0.92,GBP=0.79,INR=83.5": one document, shared by every orders instance. */
@Document(collection = "currencyRates")
public class CurrencyRates {
    public static final String ID = "rates";

    @Id
    private String id = ID;
    private String rates;
    private Date updatedAt;

    public CurrencyRates() {
    }

    public CurrencyRates(String rates, Date updatedAt) {
        this.rates = rates;
        this.updatedAt = updatedAt;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRates() {
        return rates;
    }

    public void setRates(String rates) {
        this.rates = rates;
    }

    public Date getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Date updatedAt) {
        this.updatedAt = updatedAt;
    }
}
