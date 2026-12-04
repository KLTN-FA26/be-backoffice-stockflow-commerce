package com.stockflow.common.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Review N-4: an id list of any length, cut into statements the driver accepts, or bound as one array. */
class IdListsTest {

    @Test
    @DisplayName("chunks keep every id once, in order, at most CHUNK each; none for no id")
    void chunks() {
        List<Integer> ids = IntStream.range(0, 2 * IdLists.CHUNK + 1).boxed().toList();

        List<List<Integer>> pieces = IdLists.chunks(ids);

        assertThat(pieces).hasSize(3);
        assertThat(pieces).allSatisfy(piece -> assertThat(piece).hasSizeLessThanOrEqualTo(IdLists.CHUNK));
        assertThat(pieces.stream().flatMap(List::stream).toList()).isEqualTo(ids);
        assertThat(IdLists.chunks(List.of())).isEmpty();
        assertThat(IdLists.CHUNK).as("far under the driver's 65,535 parameters").isLessThan(65_535);
        assertThatThrownBy(() -> IdLists.chunks(ids, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("uuidArray is a PostgreSQL array literal of the ids, for one uuid[] parameter")
    void uuidArray() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        assertThat(IdLists.uuidArray(List.of(first, second))).isEqualTo("{" + first + "," + second + "}");
        assertThat(IdLists.uuidArray(List.of())).isEqualTo("{}");
    }
}
