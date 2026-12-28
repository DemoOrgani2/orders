package works.weave.socks.orders.entities;

import org.springframework.data.annotation.Id;

public class Card {

    @Id
    private String id;

    private String longNum;
    private String expires;
    /** Only while charging (read from the user service, sent to payment); never stored, and left out when empty. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String ccv;

    public Card() {
    }

    public Card(String id, String longNum, String expires, String ccv) {
        this.id = id;
        this.longNum = longNum;
        this.expires = expires;
        this.ccv = ccv;
    }

    public Card(String longNum, String expires, String ccv) {
        this(null, longNum, expires, ccv);
    }

    @Override
    public String toString() {
        return "Card{" +
                "id=" + id +
                ", longNum='" + mask(longNum) + '\'' +   // never the full number or the CVV, even in logs
                ", expires='" + expires + '\'' +
                '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        Card card = (Card) o;

        return getId().equals(card.getId());

    }

    @Override
    public int hashCode() {
        return getId().hashCode();
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getLongNum() {
        return longNum;
    }

    public void setLongNum(String longNum) {
        this.longNum = longNum;
    }

    public String getExpires() {
        return expires;
    }

    public void setExpires(String expires) {
        this.expires = expires;
    }

    public String getCcv() {
        return ccv;
    }

    public void setCcv(String ccv) {
        this.ccv = ccv;
    }

    /**
     * What orders keeps of a card: the last four digits of the number and the expiry, never the full number or the
     * security code (the full card goes only to the payment service, to charge it).
     */
    public static Card masked(Card card) {
        if (card == null) {
            return null;
        }
        return new Card(card.getId(), mask(card.getLongNum()), card.getExpires(), null);
    }

    /** "5544154011345918" -> "************5918"; already-masked or short values keep at most their last 4. */
    public static String mask(String number) {
        if (number == null) {
            return null;
        }
        String digits = number.replaceAll("[^0-9]", "");
        String last4 = digits.length() >= 4 ? digits.substring(digits.length() - 4) : digits;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.max(0, Math.min(number.length(), 19) - last4.length()); i++) {
            out.append('*');
        }
        return out.append(last4).toString();
    }
}
