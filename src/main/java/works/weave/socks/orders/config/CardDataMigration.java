package works.weave.socks.orders.config;

import com.mongodb.BasicDBObject;
import com.mongodb.DBCollection;
import com.mongodb.DBCursor;
import com.mongodb.DBObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.stereotype.Component;
import works.weave.socks.orders.entities.Card;

/**
 * Removes card data that orders used to keep: on start, every order still holding a card security code or a full
 * card number keeps only the last four digits (and the expiry), and loses any cards copied with the customer. Safe
 * to run again: orders already masked are not matched.
 */
@Component
public class CardDataMigration implements ApplicationListener<ApplicationReadyEvent> {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    @Autowired
    private MongoOperations mongo;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        try {
            DBCollection orders = mongo.getCollection("customerOrder");
            DBObject unmasked = new BasicDBObject("$or", java.util.Arrays.asList(
                    new BasicDBObject("card.ccv", new BasicDBObject("$exists", true)),
                    new BasicDBObject("card.longNum", java.util.regex.Pattern.compile("([0-9][^0-9]*){5}")),
                    new BasicDBObject("customer.cards.0", new BasicDBObject("$exists", true))));
            int fixed = 0;
            try (DBCursor cursor = orders.find(unmasked, new BasicDBObject("card.longNum", 1))) {
                for (DBObject o : cursor) {
                    Object card = o.get("card");
                    String number = card instanceof DBObject ? (String) ((DBObject) card).get("longNum") : null;
                    BasicDBObject set = new BasicDBObject("customer.cards", new java.util.ArrayList<>());
                    if (number != null) {
                        set.append("card.longNum", Card.mask(number));
                    }
                    orders.update(new BasicDBObject("_id", o.get("_id")),
                            new BasicDBObject("$set", set).append("$unset", new BasicDBObject("card.ccv", "")));
                    fixed++;
                }
            }
            if (fixed > 0) {
                LOG.info("Card data removed from " + fixed + " stored orders (last four digits kept)");
            }
        } catch (RuntimeException e) {
            LOG.error("CARD DATA NOT REMOVED from stored orders (will try again at the next start): " + e);
        }
    }
}
