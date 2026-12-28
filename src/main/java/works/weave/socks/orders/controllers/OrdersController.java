package works.weave.socks.orders.controllers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.rest.webmvc.RepositoryRestController;
import org.springframework.hateoas.Resource;
import org.springframework.hateoas.mvc.TypeReferences;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import works.weave.socks.orders.config.OrdersConfigurationProperties;
import works.weave.socks.orders.entities.Membership;
import works.weave.socks.orders.entities.*;
import works.weave.socks.orders.repositories.CustomerOrderRepository;
import works.weave.socks.orders.resources.NewOrderResource;
import works.weave.socks.orders.services.AsyncGetService;
import works.weave.socks.orders.config.ApiTokens;
import works.weave.socks.orders.services.CouponService;
import works.weave.socks.orders.services.CurrencyService;
import works.weave.socks.orders.services.InventoryService;
import works.weave.socks.orders.services.MembershipService;
import works.weave.socks.orders.values.AppliedDiscount;
import works.weave.socks.orders.values.PaymentRequest;
import works.weave.socks.orders.values.PaymentResponse;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


@RepositoryRestController
public class OrdersController {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    @Autowired
    private OrdersConfigurationProperties config;

    @Autowired
    private AsyncGetService asyncGetService;

    @Autowired
    private CustomerOrderRepository customerOrderRepository;

    @Autowired
    private CouponService couponService;

    @Autowired
    private MembershipService membershipService;

    @Autowired
    private InventoryService inventoryService;

    @Autowired
    private works.weave.socks.orders.services.CatalogueService catalogueService;

    @Autowired
    private CurrencyService currencyService;

    @Autowired
    private works.weave.socks.orders.config.ApiTokens tokens;

    @Autowired
    private works.weave.socks.orders.config.OrderLinks links;

    @Autowired
    private works.weave.socks.orders.services.LoyaltyService loyalty;

    @Autowired
    private works.weave.socks.orders.config.LoyaltyConfig loyaltyRules;

    @Value(value = "${http.timeout:5}")
    private long timeout;

    @Value(value = "${orders.max-quantity-per-item:20}")
    private int maxQuantityPerItem;

    @Value(value = "${orders.cancel-window-minutes:60}")
    private long cancelWindowMinutes;

    @ResponseStatus(HttpStatus.CREATED)
    @RequestMapping(path = "/orders", consumes = MediaType.APPLICATION_JSON_VALUE, method = RequestMethod.POST)
    public
    @ResponseBody
    CustomerOrder newOrder(@RequestBody NewOrderResource item,
                           @RequestHeader(value = ApiTokens.INTERNAL_HEADER, required = false) String internalToken) {
        // Only the shop places orders, for its logged-in customer: anything else on the network could otherwise
        // charge a customer's saved card, or have orders fetch any address it names.
        tokens.requireInternal(internalToken);
        try {

            if (item.address == null || item.customer == null || item.card == null
                    || (item.items == null && item.buyNow == null)) {
                throw new InvalidOrderException("Invalid order request. Order requires customer, address, card and items.");
            }
            NewOrderResource.BuyNow buyNow = item.buyNow;
            // What the shopper is told to check if the order is refused: the basket, or the buy-now order page.
            String checkYour = buyNow != null ? "order" : "basket";
            if (buyNow != null) {
                if (buyNow.quantity == null || buyNow.quantity < 1) {
                    throw new InvalidOrderException("Invalid order request. Item quantities must be at least 1.");
                }
                if (buyNow.quantity > maxQuantityPerItem) {
                    throw new InvalidOrderException("You can order at most " + maxQuantityPerItem + " of each sock.");
                }
            }
            if (item.expectedTotal == null) {
                throw new InvalidOrderException("Invalid order request. The total shown to the customer is required.");
            }
            // The links must name the configured user and carts services, and the customer's own cart: orders
            // fetches them, prices from the cart and charges the card.
            links.check(item);
            int points = item.points == null ? 0 : item.points;
            if (points < 0 || points > 10_000_000) {
                throw new InvalidOrderException("Invalid order request.");
            }


            LOG.debug("Starting calls");
            Future<Resource<Address>> addressFuture = asyncGetService.getResource(item.address, new TypeReferences
                    .ResourceType<Address>() {
            });
            Future<Resource<Customer>> customerFuture = asyncGetService.getResource(item.customer, new TypeReferences
                    .ResourceType<Customer>() {
            });
            Future<Resource<Card>> cardFuture = asyncGetService.getResource(item.card, new TypeReferences
                    .ResourceType<Card>() {
            });
            // Buy now: no cart. The one sock is priced from the catalogue, and the customer's cart is not read (and
            // never changed: orders does not change carts).
            Future<List<Item>> itemsFuture = buyNow != null ? null : asyncGetService.getDataList(item.items, new
                    ParameterizedTypeReference<List<Item>>() {
            });
            LOG.debug("End of calls.");

            List<Item> items = buyNow != null
                    ? java.util.Collections.singletonList(catalogueService.buyNowItem(buyNow.itemId, buyNow.quantity))
                    : itemsFuture.get(timeout, TimeUnit.SECONDS);
            if (items == null || items.isEmpty()) {
                throw new InvalidOrderException("Invalid order request. The cart is empty.");
            }
            java.util.Map<String, Integer> perItem = new java.util.HashMap<>();
            for (Item i : items) {
                if (i.getQuantity() <= 0 || i.getUnitPrice() < 0) {
                    throw new InvalidOrderException("Invalid order request. Item quantities must be at least 1.");
                }
                if (perItem.merge(i.getItemId(), i.getQuantity(), Integer::sum) > maxQuantityPerItem) {
                    throw new InvalidOrderException("You can order at most " + maxQuantityPerItem
                            + " of each sock. Please update your " + checkYour + ".");
                }
            }
            // Priced in the shopper's currency: each catalogue (USD) price is converted once, and everything below
            // is computed on the converted prices, exactly as the shop's pages do.
            String currency = currencyService.code(item.currency);
            java.math.BigDecimal rate = currencyService.rate(currency);
            java.util.function.UnaryOperator<BigDecimal> fromBase = base -> CurrencyService.convert(base, rate);
            List<Item> pricedItems = new java.util.ArrayList<>();
            for (Item i : items) {
                pricedItems.add(new Item(i.getId(), i.getItemId(), i.getQuantity(),
                        fromBase.apply(CouponService.money(i.getUnitPrice())).doubleValue()));
            }
            BigDecimal subtotal = calculateSubtotal(pricedItems);
            String customerId = parseId(customerFuture.get(timeout, TimeUnit.SECONDS).getId().getHref());
            if (!customerId.equals(links.customerIdOf(item.customer))) {
                throw new InvalidOrderException("Invalid order request.");
            }
            // Premium members: 10% off the items, then free shipping. Decided here, never by the client.
            // A membership that is due renews with this order (charging the fee), and the basket showed member prices
            // for it. So first price the order as shown (checking the coupon too), and refuse it if the shopper saw
            // another total, before any stock is taken or anything charged (the renewal included). Then renew; if the
            // renewal does not go through, do not place the order at other prices.
            Date now = Calendar.getInstance().getTime();
            Membership membershipBefore = membershipService.find(customerId);
            boolean renewalWasDue = MembershipService.isRenewalDue(membershipBefore, now);
            boolean shownAsMember = renewalWasDue || (membershipBefore != null && membershipBefore.isCurrent(now));
            BigDecimal standardShipping = fromBase.apply(MembershipService.STANDARD_SHIPPING);
            Pricing quoted = price(item.coupon, subtotal, shownAsMember, standardShipping, customerId, fromBase, points, rate,
                    checkYour);
            checkShownTotal(item.expectedTotal, quoted.total, currency, checkYour);
            if (points > 0 && loyalty.balance(customerId) < points) {
                throw new InvalidOrderException("You do not have " + points + " loyalty points any more. Your order was "
                        + "not placed: please check your " + checkYour + ".");
            }

            // Take the stock (all items or none) before charging, so nothing is charged for an order that cannot be
            // filled. Given back below if the order is not placed.
            String stockReservation = inventoryService.reserve(items,
                    buyNow != null ? "Please choose a smaller quantity" : InventoryService.BASKET_ADVICE);
            boolean placed = false;
            boolean charged = false;
            String[] spentWith = new String[1]; // payment reference the points were spent with, if any
            try {
                boolean member = membershipService.isMemberRenewing(customerId, now);
                if (renewalWasDue && !member) {
                    throw new InvalidOrderException("Your Premium renewal could not be completed, so member prices no "
                            + "longer apply. Your order was not placed: please check your " + checkYour + ".");
                }
                // Membership changed in between (e.g. ended a moment ago): re-price, and check the shown total again.
                Pricing pricing = member == shownAsMember ? quoted
                        : price(item.coupon, subtotal, member, standardShipping, customerId, fromBase, points, rate, checkYour);
                BigDecimal memberDiscount = pricing.memberDiscount;
                BigDecimal shipping = pricing.shipping;
                AppliedDiscount appliedDiscount = pricing.coupon;
                BigDecimal discount = pricing.discount;
                if (appliedDiscount != null) {
                    // Use up the coupon atomically before charging; given back below if the order fails.
                    couponService.reserve(appliedDiscount.getCode(), customerId);
                    LOG.info("Applying coupon " + appliedDiscount.getCode() + ": -" + discount);
                }
                // Names this charge at the payment service (which refunds only charges it recorded, at most once),
                // and the loyalty points spent on it.
                String paymentReference = java.util.UUID.randomUUID().toString();
                boolean completed = false;
                boolean pointsSpent = false;
                try {
                    BigDecimal total = pricing.total;
                    checkShownTotal(item.expectedTotal, total, currency, checkYour);
                    BigDecimal amount = total; // exact, to payment and to the order record
                    // Spend the points before charging (atomically: never more than the customer has); given back
                    // below if the order fails before payment.
                    if (points > 0) {
                        if (!loyalty.redeem(customerId, paymentReference, points, now)) {
                            throw new InvalidOrderException("You do not have " + points + " loyalty points any more. "
                                    + "Your order was not placed and you have not been charged: please check your "
                                    + checkYour + ".");
                        }
                        pointsSpent = true;
                        spentWith[0] = paymentReference;
                    }

                    // Call payment service to make sure they've paid
                    PaymentRequest paymentRequest = new PaymentRequest(
                            addressFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                            cardFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                            customerFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                            amount);
                    paymentRequest.setReference(paymentReference);
                    paymentRequest.setCurrency(currency);
                    // Nothing to pay (loyalty points covered the items and there is no shipping to pay): no charge,
                    // and so nothing to refund later.
                    boolean nothingToPay = amount.signum() == 0;
                    if (nothingToPay) {
                        LOG.info("Order of " + customerId + " fully paid with " + points + " loyalty points: no charge");
                    } else {
                        LOG.info("Sending payment request " + paymentReference + ": " + amount + " " + currency);
                    }
                    Future<PaymentResponse> paymentFuture = nothingToPay ? null : asyncGetService.postPayment(
                            config.getPaymentUri(),
                            paymentRequest,
                            new ParameterizedTypeReference<PaymentResponse>() {
                            });
                    PaymentResponse paymentResponse = null;
                    boolean paymentUnknown = false;
                    try {
                        if (nothingToPay) {
                            paymentResponse = new PaymentResponse(true, "Nothing to pay");
                        } else {
                            paymentResponse = paymentFuture.get(timeout, TimeUnit.SECONDS);
                        }
                        LOG.info("Received payment response: " + paymentResponse);
                    } catch (TimeoutException | ExecutionException e) {
                        if (e instanceof ExecutionException && paymentNotTaken(e.getCause())) {
                            LOG.warn("Payment not taken for " + customerId + ": " + e.getCause());
                            throw new PaymentDeclinedException("The payment could not be completed, so your order was "
                                    + "not placed and you have not been charged. Please try again.");
                        }
                        // Sent, but no answer: the card may have been charged.
                        LOG.warn("Payment outcome unknown for " + customerId + " (" + amount + "): " + e);
                        paymentUnknown = true;
                    }
                    if (!paymentUnknown) {
                        if (paymentResponse == null) {
                            throw new PaymentDeclinedException("Unable to parse authorisation packet");
                        }
                        if (!paymentResponse.isAuthorised()) {
                            throw new PaymentDeclinedException(paymentResponse.getMessage());
                        }
                    }
                    // From here the customer has been (or may have been) charged, so the order must be recorded
                    // and keeps its stock and coupon even if something below fails.
                    charged = true;

                    // Not shipped yet: the shipment is held until the customer's cancellation window has closed
                    // (ShipmentDispatcher sends it then), so an order cancelled in time never reaches shipping.
                    Shipment shipment = null;

                    // The order keeps only the last four digits of the card (never the full number or the security
                    // code), and none of the customer's other cards.
                    Customer customerRecord = customerFuture.get(timeout, TimeUnit.SECONDS).getContent();
                    if (customerRecord != null) {
                        customerRecord.setCards(new java.util.ArrayList<>());
                    }
                    CustomerOrder order = new CustomerOrder(
                            null,
                            customerId,
                            customerRecord,
                            addressFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                            works.weave.socks.orders.entities.Card.masked(cardFuture.get(timeout, TimeUnit.SECONDS).getContent()),
                            pricedItems,
                            shipment,
                            Calendar.getInstance().getTime(),
                            amount.doubleValue());
                    order.setSubtotal(subtotal.doubleValue());
                    order.setShipping(shipping.doubleValue());
                    order.setDiscount(discount.doubleValue());
                    order.setMember(member);
                    order.setMemberDiscount(memberDiscount.doubleValue());
                    order.setShippingWaived(member ? standardShipping.doubleValue() : 0d);
                    order.setCurrency(currency);
                    order.setExchangeRate(rate.toPlainString());
                    order.setStatus(paymentUnknown ? CustomerOrder.STATUS_PAYMENT_UNCONFIRMED : CustomerOrder.STATUS_PLACED);
                    if (!paymentUnknown) {
                        order.setConfirmedAt(order.getDate()); // paid: confirmed as it is placed
                    }
                    order.setStockReservation(stockReservation);
                    order.setBuyNow(buyNow != null);
                    // The reference also keys the points spent; no charge was recorded under it when nothing was paid
                    // (refundDue is 0 then, so nothing is ever refunded against it).
                    order.setPaymentReference(paymentReference);
                    order.setLoyaltyEligible(true);
                    order.setLoyaltyPointsPerUsd(loyaltyRules.getPointsPerUsd());
                    order.setLoyaltyPointCents(loyaltyRules.getPointCents());
                    order.setPointsRedeemed(points);
                    order.setPointsDiscount(pricing.pointsDiscount.doubleValue());
                    order.setCancellableUntil(new Date(order.getDate().getTime() + cancelWindowMinutes * 60_000L));
                    order.setShipAfter(order.getCancellableUntil());
                    if (appliedDiscount != null) {
                        order.setCouponCode(appliedDiscount.getCode());
                        order.setCouponType(appliedDiscount.getType().name());
                        order.setCouponValue(appliedDiscount.getValue().doubleValue());
                    }
                    LOG.debug("Received data: " + order.toString());

                    CustomerOrder savedOrder = customerOrderRepository.save(order);
                    LOG.debug("Saved order: " + savedOrder);
                    completed = true;
                    placed = true;
                    if (paymentUnknown) {
                        throw new PaymentUnconfirmedException("We could not confirm your payment, so order "
                                + savedOrder.getId() + " is on hold until we have checked it with the payment provider. "
                                + "Please do not order again: you will see the result in your orders.");
                    }
                    return savedOrder;
                } finally {
                    if (!completed && appliedDiscount != null && !charged) {
                        couponService.release(appliedDiscount.getCode(), customerId);
                    }
                    if (!completed && pointsSpent && !charged) {
                        loyalty.returnRedeemed(customerId, paymentReference, points, new Date());
                    }
                }
            } finally {
                if (!placed && !charged) {
                    inventoryService.release(stockReservation);
                } else if (!placed) {
                    // Charged, but the order could not be saved: keep the stock for the goods that were paid for.
                    LOG.error("ORDER NOT SAVED AFTER PAYMENT: customer " + item.customer + ", stock reservation "
                            + stockReservation + " kept. Record or refund the payment, then release the reservation "
                            + "on catalogue (POST /stock/reservations/" + stockReservation + "/release) if refunded."
                            + (spentWith[0] == null ? "" : " The customer also spent " + points + " loyalty points ("
                            + "ledger entry redeem:" + spentWith[0] + "): if refunded, give them back with POST /loyalty/"
                            + customerId + "/return?paymentReference=" + spentWith[0] + " (applies once, also if the "
                            + "order turns out to exist and is cancelled later)."));
                }
            }
        } catch (TimeoutException e) {
            throw new IllegalStateException("Unable to create order due to timeout from one of the services.", e);
        } catch (InterruptedException | IOException | ExecutionException e) {
            throw new IllegalStateException("Unable to create order due to unspecified IO error.", e);
        }
    }

    /**
     * True if the payment request certainly did not take any money: the payment service could not be reached
     * (connection refused, unknown host) or it answered with an error status. A timeout is not such a case.
     */
    static boolean paymentNotTaken(Throwable cause) {
        if (cause instanceof HttpStatusCodeException) {
            return true;
        }
        if (cause instanceof ResourceAccessException) {
            Throwable io = cause.getCause();
            return io instanceof ConnectException || io instanceof UnknownHostException;
        }
        return false;
    }

    private String parseId(String href) {
        Pattern idPattern = Pattern.compile("[\\w-]+$");
        Matcher matcher = idPattern.matcher(href);
        if (!matcher.find()) {
            throw new IllegalStateException("Could not parse user ID from: " + href);
        }
        return matcher.group(0);
    }

//    TODO: Add link to shipping
//    @RequestMapping(method = RequestMethod.GET, value = "/orders")
//    public @ResponseBody
//    ResponseEntity<?> getOrders() {
//        List<CustomerOrder> customerOrders = customerOrderRepository.findAll();
//
//        Resources<CustomerOrder> resources = new Resources<>(customerOrders);
//
//        resources.forEach(r -> r);
//
//        resources.add(linkTo(methodOn(ShippingController.class, CustomerOrder.getShipment::ge)).withSelfRel());
//
//        // add other links as needed
//
//        return ResponseEntity.ok(resources);
//    }

    private BigDecimal calculateSubtotal(List<Item> items) {
        BigDecimal subtotal = BigDecimal.ZERO;
        for (Item i : items) {
            subtotal = subtotal.add(CouponService.money(i.getUnitPrice()).multiply(BigDecimal.valueOf(i.getQuantity())));
        }
        return subtotal.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * An order's price: member discount, then the coupon (checked, not used up) on what is left, then loyalty points
     * on what is left of the items, then shipping.
     */
    static final class Pricing {
        final BigDecimal memberDiscount;
        final BigDecimal shipping;
        final AppliedDiscount coupon;
        final BigDecimal discount;
        final BigDecimal pointsDiscount;
        final BigDecimal total;

        Pricing(BigDecimal memberDiscount, BigDecimal shipping, AppliedDiscount coupon, BigDecimal discount,
                BigDecimal pointsDiscount, BigDecimal total) {
            this.memberDiscount = memberDiscount;
            this.shipping = shipping;
            this.coupon = coupon;
            this.discount = discount;
            this.pointsDiscount = pointsDiscount;
            this.total = total;
        }
    }

    private Pricing price(String coupon, BigDecimal subtotal, boolean member, BigDecimal standardShipping,
                          String customerId, java.util.function.UnaryOperator<BigDecimal> fromBase, int points,
                          BigDecimal rate, String checkYour) {
        BigDecimal memberDiscount = member ? MembershipService.memberDiscount(subtotal) : BigDecimal.ZERO.setScale(2);
        BigDecimal shipping = member ? BigDecimal.ZERO.setScale(2) : standardShipping;
        BigDecimal afterMemberDiscount = subtotal.subtract(memberDiscount);
        // The coupon stacks on the member price; its minimum order is checked against the item subtotal. Checked
        // before taking payment, so a bad code never results in a charge.
        AppliedDiscount applied = null;
        BigDecimal discount = BigDecimal.ZERO.setScale(2);
        if (coupon != null && !coupon.trim().isEmpty()) {
            applied = couponService.apply(coupon, subtotal, afterMemberDiscount, customerId,
                    Calendar.getInstance().getTime(), fromBase);
            discount = applied.getDiscount();
        }
        // Points pay for items only (not shipping), and never more than is left of them.
        BigDecimal itemsLeft = afterMemberDiscount.subtract(discount);
        BigDecimal pointsDiscount = works.weave.socks.orders.values.LoyaltyRules.valueOf(points, rate, loyaltyRules.getPointCents());
        if (pointsDiscount.compareTo(itemsLeft) > 0) {
            throw new InvalidOrderException("That is more loyalty points than this order's items cost. Please check your "
                    + checkYour + ".");
        }
        BigDecimal total = itemsLeft.subtract(pointsDiscount).add(shipping).setScale(2, RoundingMode.HALF_UP);
        return new Pricing(memberDiscount, shipping, applied, discount, pointsDiscount, total);
    }

    /** Refuses the order if the shopper was shown another total (prices, rates, membership or coupon changed). */
    private void checkShownTotal(BigDecimal expectedTotal, BigDecimal total, String currency, String checkYour) {
        if (expectedTotal != null && expectedTotal.compareTo(total) != 0) {
            LOG.info("Order refused: shown " + expectedTotal + " " + currency + ", now " + total);
            throw new PriceChangedException("Prices have changed since your " + checkYour + " was shown: it now comes "
                    + "to " + total.toPlainString() + " " + currency + ". Your order was not placed and you have not "
                    + "been charged. Please check your " + checkYour + ".");
        }
    }

    @ResponseStatus(value = HttpStatus.CONFLICT)
    public static class PriceChangedException extends IllegalStateException {
        public PriceChangedException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    public class PaymentDeclinedException extends IllegalStateException {
        public PaymentDeclinedException(String s) {
            super(s);
        }
    }

    /** The order was recorded, on hold: the payment was sent but its outcome is not known. */
    @ResponseStatus(value = HttpStatus.SERVICE_UNAVAILABLE)
    public class PaymentUnconfirmedException extends IllegalStateException {
        public PaymentUnconfirmedException(String s) {
            super(s);
        }
    }

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    public class InvalidOrderException extends IllegalStateException {
        public InvalidOrderException(String s) {
            super(s);
        }
    }
}
