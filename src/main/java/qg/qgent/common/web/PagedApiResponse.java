package qg.qgent.common.web;

import qg.qgent.common.dto.PageInfo;
import qg.qgent.common.dto.PageSlice;

import java.util.List;

public record PagedApiResponse<T>(List<T> data, PageInfo page, String requestId) {
    public static <T> PagedApiResponse<T> ok(PageSlice<T> slice) {
        return new PagedApiResponse<>(slice.data(), slice.page(), RequestIdFilter.currentRequestId());
    }
}
