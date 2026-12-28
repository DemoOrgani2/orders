package works.weave.socks.orders.repositories;

import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.data.rest.core.annotation.RepositoryRestResource;
import org.springframework.data.rest.core.annotation.RestResource;
import works.weave.socks.orders.entities.CustomerOrder;

import java.util.List;

/**
 * Orders are exposed over REST read-only: they are created only by OrdersController (which prices them) and
 * never changed or deleted over HTTP, so recorded totals and member savings cannot be rewritten.
 */
@RepositoryRestResource(path = "orders", itemResourceRel = "order")
public interface CustomerOrderRepository extends MongoRepository<CustomerOrder, String> {
    /**
     * A customer's orders, oldest first (GET /orders/search/customerId?custId=). Sorted by the query itself: the
     * "sort" request parameter is not applied to this method, and MongoDB's natural order changes with the indexes.
     */
    @RestResource(path = "customerId")
    List<CustomerOrder> findByCustomerIdOrderByDateAsc(@Param("custId") String id);

    @Override
    @RestResource(exported = false)
    <S extends CustomerOrder> S save(S entity);

    @Override
    @RestResource(exported = false)
    void delete(String id);

    @Override
    @RestResource(exported = false)
    void delete(CustomerOrder entity);
}
