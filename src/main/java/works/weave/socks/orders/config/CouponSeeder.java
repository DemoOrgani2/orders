package works.weave.socks.orders.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;
import works.weave.socks.orders.entities.Coupon;
import works.weave.socks.orders.repositories.CouponRepository;
import works.weave.socks.orders.values.DiscountType;

import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;

/** Adds demo coupons on first start, when the coupon collection is empty. Disable with coupons.seed=false. */
@Component
public class CouponSeeder implements CommandLineRunner {
    private final Logger LOG = LoggerFactory.getLogger(getClass());

    @Autowired
    private CouponRepository couponRepository;

    @Value("${coupons.seed:true}")
    private boolean seed;

    @Override
    public void run(String... args) {
        if (!seed) {
            return;
        }
        try {
            if (couponRepository.count() > 0) {
                return;
            }
            couponRepository.save(Arrays.asList(
                    new Coupon("WELCOME10", DiscountType.PERCENTAGE, 10F, 0F, null,
                            "10% off your first order with it (once per customer)", 0, 1),
                    new Coupon("SAVE5", DiscountType.FIXED, 5F, 20F, null,
                            "$5 off orders of $20 or more"),
                    new Coupon("SOCKS20", DiscountType.PERCENTAGE, 20F, 50F, daysFromNow(90),
                            "20% off orders of $50 or more, for 90 days, first 100 orders", 100, 0),
                    new Coupon("EXPIRED15", DiscountType.PERCENTAGE, 15F, 0F, daysFromNow(-1),
                            "Expired demo coupon")));
            LOG.info("Seeded demo coupons");
        } catch (RuntimeException e) {
            // Never block start-up on demo data.
            LOG.warn("Could not seed demo coupons: " + e.getMessage());
        }
    }

    private static Date daysFromNow(int days) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, days);
        return c.getTime();
    }
}
