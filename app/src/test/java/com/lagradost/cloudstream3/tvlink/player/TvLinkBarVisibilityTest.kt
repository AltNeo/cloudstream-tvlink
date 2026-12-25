package com.lagradost.cloudstream3.tvlink.player

import com.lagradost.cloudstream3.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvLinkBarVisibilityTest {
    private val resultDestination = R.id.navigation_results_phone
    private val playerDestination = R.id.navigation_player
    private val hidden = setOf(
        R.id.navigation_results_phone,
        R.id.navigation_results_tv,
        R.id.navigation_player,
    )

    @Test
    fun result_bar_shows_only_on_phone_result_page_with_active_tv_player() {
        assertTrue(
            TvLinkBarVisibility.showOnResultPage(
                isPhoneRole = true,
                destinationId = resultDestination,
                resultPhoneDestinationId = resultDestination,
                playerActive = true,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showOnResultPage(
                isPhoneRole = true,
                destinationId = resultDestination,
                resultPhoneDestinationId = resultDestination,
                playerActive = false,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showOnResultPage(
                isPhoneRole = true,
                destinationId = resultDestination,
                resultPhoneDestinationId = resultDestination,
                playerActive = true,
                castActive = true,
            ),
        )
    }

    @Test
    fun result_bar_never_shows_on_player_or_tv_or_unknown_destination() {
        assertFalse(
            TvLinkBarVisibility.showOnResultPage(
                isPhoneRole = true,
                destinationId = playerDestination,
                resultPhoneDestinationId = resultDestination,
                playerActive = true,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showOnResultPage(
                isPhoneRole = false,
                destinationId = resultDestination,
                resultPhoneDestinationId = resultDestination,
                playerActive = true,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showOnResultPage(
                isPhoneRole = true,
                destinationId = null,
                resultPhoneDestinationId = resultDestination,
                playerActive = true,
                castActive = false,
            ),
        )
    }

    @Test
    fun holder_bar_stays_phone_only_hidden_on_result_and_player_and_hides_for_cast() {
        assertTrue(
            TvLinkBarVisibility.showInHolder(
                true,
                destinationId = R.id.navigation_home,
                hiddenDestinationIds = hidden,
                playerActive = true,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showInHolder(
                true,
                destinationId = R.id.navigation_home,
                hiddenDestinationIds = hidden,
                playerActive = true,
                castActive = true,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showInHolder(
                true,
                destinationId = R.id.navigation_home,
                hiddenDestinationIds = hidden,
                playerActive = false,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showInHolder(
                true,
                destinationId = resultDestination,
                hiddenDestinationIds = hidden,
                playerActive = true,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showInHolder(
                true,
                destinationId = playerDestination,
                hiddenDestinationIds = hidden,
                playerActive = true,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showInHolder(
                true,
                destinationId = null,
                hiddenDestinationIds = hidden,
                playerActive = true,
                castActive = false,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showInHolder(
                false,
                destinationId = R.id.navigation_home,
                hiddenDestinationIds = hidden,
                playerActive = true,
                castActive = false,
            ),
        )
    }
    @Test
    fun bar_row_insets_bottom_navigation_and_gesture_area_when_nav_not_above_it() {
        // Result overlay and landscape/hidden bottom nav sit at the window bottom.
        assertTrue(TvLinkBarVisibility.needsBottomInset(restrictToResultPage = true, bottomNavVisible = true))
        assertTrue(TvLinkBarVisibility.needsBottomInset(restrictToResultPage = false, bottomNavVisible = false))
        // Portrait holder is already above nav_view (which carries the bottom inset).
        assertFalse(TvLinkBarVisibility.needsBottomInset(restrictToResultPage = false, bottomNavVisible = true))
    }

    @Test
    fun local_player_hides_media_bar_in_holder_and_result_overlay() {
        assertFalse(
            TvLinkBarVisibility.showInHolder(
                isPhoneRole = true,
                destinationId = R.id.navigation_home,
                hiddenDestinationIds = hidden,
                playerActive = true,
                castActive = false,
                localPlayerOpen = true,
            ),
        )
        assertFalse(
            TvLinkBarVisibility.showOnResultPage(
                isPhoneRole = true,
                destinationId = resultDestination,
                resultPhoneDestinationId = resultDestination,
                playerActive = true,
                castActive = false,
                localPlayerOpen = true,
            ),
        )
    }

}
