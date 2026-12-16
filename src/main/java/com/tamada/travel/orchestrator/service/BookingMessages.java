package com.tamada.travel.orchestrator.service;

import com.tamada.travel.orchestrator.model.BookingType;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.Locale;

public final class BookingMessages {
    private BookingMessages() {}

    public static String serviceName(BookingType type) {
        if (type == null) {
            return "услуги";
        }
        return switch (type) {
            case FLIGHT -> "авиабилета";
            case HOTEL -> "отеля";
            case INSURANCE -> "страховки";
            case TRANSFER -> "трансфера";
        };
    }

    public static String cancelled(BookingType type) {
        return "Бронирование " + serviceName(type) + " отменено.";
    }

    static String priceChanged(String service, BigDecimal oldPrice, BigDecimal newPrice) {
        return "Цена " + service + " изменилась с " + money(oldPrice) + " до " + money(newPrice) + ".";
    }

    static String priceConfirmed(BigDecimal total) {
        return "Вы подтвердили новую стоимость заказа в размере " + money(total) + ".";
    }

    static String money(BigDecimal amount) {
        NumberFormat format = NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU"));
        format.setMaximumFractionDigits(2);
        format.setMinimumFractionDigits(amount.stripTrailingZeros().scale() > 0 ? 2 : 0);
        return format.format(amount) + " ₽";
    }
}
