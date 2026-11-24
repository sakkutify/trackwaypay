package io.github.sakkutify.trackwaypay;

import java.util.UUID;

record WebhookPayload(long eventId, UUID merchantId, UUID paymentId, String orderReference,
                      long amountPaise, String type) {}