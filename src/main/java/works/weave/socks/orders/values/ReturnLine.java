package works.weave.socks.orders.values;

/** Units of one sock sent back in a return request, as ordered (unit price in the order's currency). */
public class ReturnLine {
    private String itemId;
    private int quantity;
    private double unitPrice;

    public ReturnLine() {
    }

    public ReturnLine(String itemId, int quantity, double unitPrice) {
        this.itemId = itemId;
        this.quantity = quantity;
        this.unitPrice = unitPrice;
    }

    public String getItemId() {
        return itemId;
    }

    public void setItemId(String itemId) {
        this.itemId = itemId;
    }

    public int getQuantity() {
        return quantity;
    }

    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    public double getUnitPrice() {
        return unitPrice;
    }

    public void setUnitPrice(double unitPrice) {
        this.unitPrice = unitPrice;
    }
}
