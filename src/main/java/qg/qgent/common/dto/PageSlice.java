package qg.qgent.common.dto;

import java.util.List;

public record PageSlice<T>(List<T> data, PageInfo page) {
}
