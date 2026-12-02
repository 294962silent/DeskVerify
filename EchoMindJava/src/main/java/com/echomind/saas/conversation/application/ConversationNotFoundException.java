package com.echomind.saas.conversation.application;

public final class ConversationNotFoundException extends RuntimeException {

    public ConversationNotFoundException() {
        super("conversation not found");
    }
}
