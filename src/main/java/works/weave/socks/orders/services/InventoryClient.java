package works.weave.socks.orders.services;

import java.util.List;

/** Stock held by the catalogue service. */
public interface InventoryClient {

    /**
     * Takes stock for every line, or none.
     *
     * @throws OutOfStockException      if any line cannot be reserved (nothing was reserved)
     * @throws InventoryUnavailableException if the catalogue could not be asked or did not answer clearly
     */
    void reserve(String reference, List<StockLine> lines);

    /**
     * Puts back what a reservation took. Safe to repeat: releasing twice, or releasing an unknown reference,
     * changes nothing.
     *
     * @throws InventoryUnavailableException if the catalogue could not be reached
     */
    void release(String reference);

    class StockLine {
        public String id;
        public int quantity;

        public StockLine() {
        }

        public StockLine(String id, int quantity) {
            this.id = id;
            this.quantity = quantity;
        }
    }

    class Shortage {
        public String id;
        public String name;
        public int requested;
        public int available;

        public Shortage() {
        }

        public Shortage(String id, String name, int requested, int available) {
            this.id = id;
            this.name = name;
            this.requested = requested;
            this.available = available;
        }
    }

    class OutOfStockException extends RuntimeException {
        private final List<Shortage> shortages;

        public OutOfStockException(List<Shortage> shortages) {
            super("Insufficient stock");
            this.shortages = shortages;
        }

        public List<Shortage> getShortages() {
            return shortages;
        }
    }

    class InventoryUnavailableException extends RuntimeException {
        public InventoryUnavailableException(String message) {
            super(message);
        }

        public InventoryUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
