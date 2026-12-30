package com.drmohammed.antiporn.ui.accountability

import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.View
import androidx.appcompat.widget.PopupMenu
import com.drmohammed.antiporn.R
import com.drmohammed.antiporn.data.local.db.entity.PartnerEntity
import com.drmohammed.antiporn.data.repository.AccountabilityRepository
import com.google.android.material.color.MaterialColors

internal object AccountabilityWardMenuHelper {

    private const val ITEM_RENAME = 1
    private const val ITEM_COPY_CODE = 2
    private const val ITEM_REVOKE = 3

    fun showWardOverflowMenu(
        anchor: View,
        partner: PartnerEntity,
        onRename: (PartnerEntity) -> Unit,
        onCopyCode: (String) -> Unit,
        onRevoke: (PartnerEntity) -> Unit
    ): PopupMenu {
        val context = anchor.context
        val popup = PopupMenu(context, anchor)
        val menu = popup.menu

        menu.add(Menu.NONE, ITEM_RENAME, 0, context.getString(R.string.menu_ward_rename))

        val canCopyCode = partner.pairingCode.isNotBlank() &&
            partner.pairingCode != AccountabilityRepository.CODE_LOCKED
        if (canCopyCode) {
            menu.add(Menu.NONE, ITEM_COPY_CODE, 1, context.getString(R.string.menu_ward_copy_code))
        }

        val dangerColor = MaterialColors.getColor(anchor, R.attr.colorDanger, 0)
        val revokeTitle = SpannableString(context.getString(R.string.menu_ward_end_supervision)).apply {
            setSpan(ForegroundColorSpan(dangerColor), 0, length, 0)
        }
        menu.add(Menu.NONE, ITEM_REVOKE, 2, revokeTitle)

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                ITEM_RENAME -> {
                    onRename(partner)
                    true
                }
                ITEM_COPY_CODE -> {
                    onCopyCode(partner.pairingCode)
                    true
                }
                ITEM_REVOKE -> {
                    onRevoke(partner)
                    true
                }
                else -> false
            }
        }
        popup.show()
        return popup
    }
}
