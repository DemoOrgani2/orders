package works.weave.socks.orders.repositories;

import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.rest.core.annotation.RepositoryRestResource;
import works.weave.socks.orders.entities.Coupon;

// Not exported through Spring Data REST: coupons are managed through CouponsController,
// which validates input and never lets a client rewrite a coupon by id.
@RepositoryRestResource(exported = false)
public interface CouponRepository extends MongoRepository<Coupon, String> {
    Coupon findByCode(String code);
}
