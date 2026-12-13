package com.simplecli.browser;

public interface BrowserConnector {
    String status();

    String connectDefault();

    String disconnect();
}
