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
import works.weave.socks.orders.config.OrdersConfigurationProperties;
import works.weave.socks.orders.entities.*;
import works.weave.socks.orders.repositories.CustomerOrderRepository;
import works.weave.socks.orders.resources.NewOrderResource;
import works.weave.socks.orders.services.AsyncGetService;
import works.weave.socks.orders.services.CouponService;
import works.weave.socks.orders.services.MembershipService;
import works.weave.socks.orders.values.AppliedDiscount;
import works.weave.socks.orders.values.PaymentRequest;
import works.weave.socks.orders.values.PaymentResponse;

import java.io.IOException;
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

    @Value(value = "${http.timeout:5}")
    private long timeout;

    @ResponseStatus(HttpStatus.CREATED)
    @RequestMapping(path = "/orders", consumes = MediaType.APPLICATION_JSON_VALUE, method = RequestMethod.POST)
    public
    @ResponseBody
    CustomerOrder newOrder(@RequestBody NewOrderResource item) {
        try {

            if (item.address == null || item.customer == null || item.card == null || item.items == null) {
                throw new InvalidOrderException("Invalid order request. Order requires customer, address, card and items.");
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
            Future<List<Item>> itemsFuture = asyncGetService.getDataList(item.items, new
                    ParameterizedTypeReference<List<Item>>() {
            });
            LOG.debug("End of calls.");

            List<Item> items = itemsFuture.get(timeout, TimeUnit.SECONDS);
            if (items == null || items.isEmpty()) {
                throw new InvalidOrderException("Invalid order request. The cart is empty.");
            }
            for (Item i : items) {
                if (i.getQuantity() <= 0 || i.getUnitPrice() < 0) {
                    throw new InvalidOrderException("Invalid order request. Item quantities must be at least 1.");
                }
            }
            BigDecimal subtotal = calculateSubtotal(items);
            String customerId = parseId(customerFuture.get(timeout, TimeUnit.SECONDS).getId().getHref());

            // Premium members: 10% off the items, then free shipping. Decided here, never by the client.
            // A membership that is due renews now (charging the fee), so the order gets the right price. If the shopper
            // was shown member prices for a renewal that then did not go through, do not place the order at other prices.
            Date now = Calendar.getInstance().getTime();
            boolean renewalWasDue = MembershipService.isRenewalDue(membershipService.find(customerId), now);
            boolean member = membershipService.isMemberRenewing(customerId, now);
            if (renewalWasDue && !member) {
                throw new InvalidOrderException("Your Premium renewal could not be completed, so member prices no "
                        + "longer apply. Your order was not placed: please check your basket.");
            }
            BigDecimal memberDiscount = member ? MembershipService.memberDiscount(subtotal) : BigDecimal.ZERO.setScale(2);
            BigDecimal shipping = MembershipService.shippingFor(member);
            BigDecimal afterMemberDiscount = subtotal.subtract(memberDiscount);

            // Check the coupon before taking payment, so a bad code never results in a charge. It stacks on
            // the member price; its minimum order is checked against the item subtotal.
            AppliedDiscount appliedDiscount = null;
            BigDecimal discount = BigDecimal.ZERO.setScale(2);
            if (item.coupon != null && !item.coupon.trim().isEmpty()) {
                appliedDiscount = couponService.apply(item.coupon, subtotal, afterMemberDiscount, customerId,
                        Calendar.getInstance().getTime());
                discount = appliedDiscount.getDiscount();
                // Use up the coupon atomically before charging; given back below if the order fails.
                couponService.reserve(appliedDiscount.getCode(), customerId);
                LOG.info("Applying coupon " + appliedDiscount.getCode() + ": -" + discount);
            }
            boolean completed = false;
            try {
                float amount = afterMemberDiscount.subtract(discount).add(shipping).floatValue();

                // Call payment service to make sure they've paid
                PaymentRequest paymentRequest = new PaymentRequest(
                        addressFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                        cardFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                        customerFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                        amount);
                LOG.info("Sending payment request: " + paymentRequest);
                Future<PaymentResponse> paymentFuture = asyncGetService.postResource(
                        config.getPaymentUri(),
                        paymentRequest,
                        new ParameterizedTypeReference<PaymentResponse>() {
                        });
                PaymentResponse paymentResponse = paymentFuture.get(timeout, TimeUnit.SECONDS);
                LOG.info("Received payment response: " + paymentResponse);
                if (paymentResponse == null) {
                    throw new PaymentDeclinedException("Unable to parse authorisation packet");
                }
                if (!paymentResponse.isAuthorised()) {
                    throw new PaymentDeclinedException(paymentResponse.getMessage());
                }

                // Ship
                Future<Shipment> shipmentFuture = asyncGetService.postResource(config.getShippingUri(), new Shipment
                        (customerId), new ParameterizedTypeReference<Shipment>() {
                });

                CustomerOrder order = new CustomerOrder(
                        null,
                        customerId,
                        customerFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                        addressFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                        cardFuture.get(timeout, TimeUnit.SECONDS).getContent(),
                        items,
                        shipmentFuture.get(timeout, TimeUnit.SECONDS),
                        Calendar.getInstance().getTime(),
                        amount);
                order.setSubtotal(subtotal.floatValue());
                order.setShipping(shipping.floatValue());
                order.setDiscount(discount.floatValue());
                order.setMember(member);
                order.setMemberDiscount(memberDiscount.floatValue());
                order.setShippingWaived(member ? MembershipService.STANDARD_SHIPPING.floatValue() : 0f);
                if (appliedDiscount != null) {
                    order.setCouponCode(appliedDiscount.getCode());
                    order.setCouponType(appliedDiscount.getType().name());
                    order.setCouponValue(appliedDiscount.getValue().floatValue());
                }
                LOG.debug("Received data: " + order.toString());

                CustomerOrder savedOrder = customerOrderRepository.save(order);
                LOG.debug("Saved order: " + savedOrder);
                completed = true;
                return savedOrder;
            } finally {
                if (!completed && appliedDiscount != null) {
                    couponService.release(appliedDiscount.getCode(), customerId);
                }
            }
        } catch (TimeoutException e) {
            throw new IllegalStateException("Unable to create order due to timeout from one of the services.", e);
        } catch (InterruptedException | IOException | ExecutionException e) {
            throw new IllegalStateException("Unable to create order due to unspecified IO error.", e);
        }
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

    @ResponseStatus(value = HttpStatus.NOT_ACCEPTABLE)
    public class PaymentDeclinedException extends IllegalStateException {
        public PaymentDeclinedException(String s) {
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
