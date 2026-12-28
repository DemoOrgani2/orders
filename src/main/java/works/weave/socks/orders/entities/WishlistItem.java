package works.weave.socks.orders.entities;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;

/**
 * A product a customer saved to their wishlist. The id is "{customerId}:{itemId}", so a product is on a customer's
 * wishlist at most once, however often it is saved.
 */
@Document(collection = "wishlist")
public class WishlistItem {
    @Id
    private String id;
    @Indexed
    private String customerId;
    private String itemId;
    /** Catalogue price (USD) when saved, to show when it has dropped since. */
    private double priceWhenAdded;
    @JsonFormat(shape = JsonFormat.Shape.STRING, pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSZ", timezone = "UTC")
    private Date addedAt;

    public WishlistItem() {
    }

    public WishlistItem(String customerId, String itemId, double priceWhenAdded, Date addedAt) {
        this.id = key(customerId, itemId);
        this.customerId = customerId;
        this.itemId = itemId;
        this.priceWhenAdded = priceWhenAdded;
        this.addedAt = addedAt;
    }

    public static String key(String customerId, String itemId) {
        return customerId + ":" + itemId;
    }

    @JsonIgnore
    public String getId() {
        return id;
    }

    @JsonIgnore
    public void setId(String id) {
        this.id = id;
    }

    @JsonIgnore
    public String getCustomerId() {
        return customerId;
    }

    @JsonIgnore
    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public String getItemId() {
        return itemId;
    }

    public void setItemId(String itemId) {
        this.itemId = itemId;
    }

    public double getPriceWhenAdded() {
        return priceWhenAdded;
    }

    public void setPriceWhenAdded(double priceWhenAdded) {
        this.priceWhenAdded = priceWhenAdded;
    }

    public Date getAddedAt() {
        return addedAt;
    }

    public void setAddedAt(Date addedAt) {
        this.addedAt = addedAt;
    }
}
