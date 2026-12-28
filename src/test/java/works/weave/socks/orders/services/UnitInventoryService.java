package works.weave.socks.orders.services;

import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import works.weave.socks.orders.entities.Item;
import works.weave.socks.orders.entities.PendingStockRelease;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static org.mockito.Matchers.any;
import static org.mockito.Matchers.anyListOf;
import static org.mockito.Matchers.anyString;
import static org.mockito.Matchers.eq;
import static org.mockito.Mockito.*;

public class UnitInventoryService {
    private InventoryClient client;
    private MongoOperations mongo;
    private InventoryService service;

    @Before
    public void setUp() {
        client = mock(InventoryClient.class);
        mongo = mock(MongoOperations.class);
        service = new InventoryService(client, mongo);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void reserveMergesRepeatedItemsIntoOneLine() {
        String ref = service.reserve(Arrays.asList(new Item(null, "a", 2, 1F), new Item(null, "b", 1, 1F),
                new Item(null, "a", 3, 1F)));
        ArgumentCaptor<List> lines = ArgumentCaptor.forClass(List.class);
        verify(client).reserve(eq(ref), lines.capture());
        List<InventoryClient.StockLine> sent = lines.getValue();
        assertEquals(2, sent.size());
        assertEquals("a", sent.get(0).id);
        assertEquals(5, sent.get(0).quantity);
        assertEquals("b", sent.get(1).id);
        assertEquals(1, sent.get(1).quantity);
    }

    @Test
    public void eachOrderGetsItsOwnReference() {
        List<Item> items = Collections.singletonList(new Item(null, "a", 1, 1F));
        assertNotEquals(service.reserve(items), service.reserve(items));
    }

    @Test
    public void shortageBecomesAMessageForTheShopper() {
        doThrow(new InventoryClient.OutOfStockException(Arrays.asList(
                new InventoryClient.Shortage("h", "Holy", 1, 0),
                new InventoryClient.Shortage("c", "Classic", 5, 2))))
                .when(client).reserve(anyString(), anyListOf(InventoryClient.StockLine.class));
        try {
            service.reserve(Collections.singletonList(new Item(null, "h", 1, 1F)));
            fail("expected OutOfStockException");
        } catch (InventoryService.OutOfStockException e) {
            assertEquals("Holy is out of stock. Only 2 of Classic are left (you asked for 5). Please update your "
                    + "basket: your order was not placed and you have not been charged.", e.getMessage());
        }
        // Nothing was reserved, so nothing to give back.
        verify(mongo, never()).upsert(any(Query.class), any(Update.class), eq(PendingStockRelease.class));
    }

    @Test
    public void buyNowShortagesAskForASmallerQuantity() {
        assertEquals("Only 1 of Holy is left (you asked for 2). Please choose a smaller quantity: your order was not "
                + "placed and you have not been charged.", InventoryService.describe(Collections.singletonList(
                new InventoryClient.Shortage("h", "Holy", 2, 1)), "Please choose a smaller quantity"));
    }

    @Test
    public void oneLeftIsSingular() {
        assertTrue(InventoryService.describe(Collections.singletonList(
                new InventoryClient.Shortage("h", "Holy", 2, 1))).startsWith("Only 1 of Holy is left (you asked for 2)."));
    }

    @Test
    public void unclearReservationRefusesTheOrderAndQueuesARelease() {
        doThrow(new InventoryClient.InventoryUnavailableException("timeout"))
                .when(client).reserve(anyString(), anyListOf(InventoryClient.StockLine.class));
        try {
            service.reserve(Collections.singletonList(new Item(null, "a", 1, 1F)));
            fail("expected InventoryUnavailableException");
        } catch (InventoryService.InventoryUnavailableException e) {
            assertTrue(e.getMessage().contains("not placed"));
        }
        verify(mongo).upsert(any(Query.class), any(Update.class), eq(PendingStockRelease.class));
    }

    @Test
    public void releaseThatFailsIsQueuedNotThrown() {
        doThrow(new InventoryClient.InventoryUnavailableException("down")).when(client).release("r1");
        service.release("r1");
        verify(mongo).upsert(any(Query.class), any(Update.class), eq(PendingStockRelease.class));
    }

    @Test
    public void releaseOfNothingDoesNothing() {
        service.release(null);
        verifyZeroInteractions(client, mongo);
    }

    @Test
    public void retryRemovesReleasesTheCatalogueConfirmed() {
        when(mongo.find(any(Query.class), eq(PendingStockRelease.class))).thenReturn(Arrays.asList(
                new PendingStockRelease("ok", null, null), new PendingStockRelease("down", null, null)));
        doThrow(new InventoryClient.InventoryUnavailableException("still down")).when(client).release("down");

        service.retryPendingReleases();

        verify(client).release("ok");
        verify(client).release("down");
        verify(mongo, times(1)).remove(any(Query.class), eq(PendingStockRelease.class));
        verify(mongo, times(1)).updateFirst(any(Query.class), any(Update.class), eq(PendingStockRelease.class));
    }

    @Test
    public void retryRunStopsAtTheFirstFailure() {
        when(mongo.find(any(Query.class), eq(PendingStockRelease.class))).thenReturn(Arrays.asList(
                new PendingStockRelease("down", null, null), new PendingStockRelease("next", null, null)));
        doThrow(new InventoryClient.InventoryUnavailableException("down")).when(client).release("down");

        service.retryPendingReleases();

        verify(client, never()).release("next"); // catalogue is down: the rest wait for the next run
        org.mockito.ArgumentCaptor<Query> q = org.mockito.ArgumentCaptor.forClass(Query.class);
        verify(mongo).find(q.capture(), eq(PendingStockRelease.class));
        assertEquals(InventoryService.RETRY_BATCH, q.getValue().getLimit());
    }
}
