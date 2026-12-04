package com.stockflow.inventory.internal.service;

import com.stockflow.common.api.PageResponse;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.security.WarehouseScope;
import com.stockflow.inventory.internal.domain.LocationDirectory;
import com.stockflow.inventory.internal.domain.LocationId;
import com.stockflow.inventory.internal.domain.StockPackageBalance;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Chooses the cartons of an LPN list (the A4 paper of scannable rows, {@code LpnListSheet}): named by LPN, or every live
 * carton - RECEIVING or IN_STOCK - standing at one location, such as the receiving area whose cartons are about to be
 * counted or put away.
 *
 * <p>What each row says is what a carton label says, so it is read by {@link StockPackageLabels} - the same checks (a
 * carton outside the caller's warehouses is 403, a closed one has nothing to print), the same names and lots, the same
 * cap of {@link StockPackageLabels#MAX_LABELS}. A location's cartons are listed by {@link StockPackageLookup}, the
 * search the carton list endpoint runs, a page at a time; a location holding more than the cap is refused on the first
 * page's total, with the same 422 as an oversized list and the location's real count.</p>
 */
@Service
public class StockPackageLists {

    private final StockPackageLabels labels;
    private final StockPackageLookup lookup;
    private final LocationDirectory locations;

    public StockPackageLists(StockPackageLabels labels, StockPackageLookup lookup, LocationDirectory locations) {
        this.labels = labels;
        this.lookup = lookup;
        this.locations = locations;
    }

    /**
     * @param location every live carton at this exact location code (any case); or null
     * @param lpns     these cartons; or null. Exactly one of the two is given, which the request validates
     * @return the rows in LPN order
     * @throws BusinessException {@code LOCATION_NOT_FOUND}, 403 for a location or a carton outside the caller's
     *         warehouses, and whatever {@link StockPackageLabels#sheetFor} refuses: {@code STOCK_PACKAGE_LABELS_EMPTY}
     *         (nothing chosen, or a location with no live carton), {@code STOCK_PACKAGE_LABELS_TOO_MANY},
     *         {@code STOCK_PACKAGE_NOT_FOUND}, {@code INVALID_STOCK_PACKAGE_TRANSITION}
     */
    public List<StockPackageLabel> listFor(String location, List<String> lpns) {
        String code = normalLocation(location);
        return labels.sheetFor(null, code == null ? lpns : lpnsAt(code));
    }

    /** Location codes are stored upper-case; a client may send either. Blank is absent. */
    public static String normalLocation(String location) {
        return location == null || location.isBlank() ? null : location.strip().toUpperCase(Locale.ROOT);
    }

    private List<String> lpnsAt(String code) {
        WarehouseScope.requireLocation(code);
        if (locations.stateOf(new LocationId(code)) == LocationDirectory.LocationState.UNKNOWN) {
            throw new BusinessException(ErrorCode.LOCATION_NOT_FOUND, "No location " + code);
        }
        List<String> lpns = new ArrayList<>();
        for (int page = 0; ; page++) {
            PageResponse<StockPackageBalance> cartons = lookup.cartons(new StockPackageLookup.CartonQuery(code, null,
                    null, page, Pages.MAX_PAGE_SIZE, "lpn"));
            if (cartons.totalElements() > StockPackageLabels.MAX_LABELS) {
                throw new BusinessException(ErrorCode.STOCK_PACKAGE_LABELS_TOO_MANY,
                        "%d cartons at %s; at most %d at a time".formatted(cartons.totalElements(), code,
                                StockPackageLabels.MAX_LABELS));
            }
            cartons.items().forEach(carton -> lpns.add(carton.lpn()));
            if (!cartons.hasNext()) {
                return lpns;
            }
        }
    }
}
