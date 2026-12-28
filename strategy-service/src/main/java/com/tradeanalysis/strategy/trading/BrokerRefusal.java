package com.tradeanalysis.strategy.trading;

/**
 * The broker answered with a client error (4xx) to a request: the order was NOT placed. Unlike a timeout or a server
 * error, nothing can have been placed, so the order may safely be sent again.
 */
public class BrokerRefusal extends TradingException {
    public BrokerRefusal(String message) { super(message); }
}
