package eu.fliegendewurst.triliumdroid.dialog

import android.graphics.Typeface
import android.util.DisplayMetrics
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import eu.fliegendewurst.triliumdroid.R
import eu.fliegendewurst.triliumdroid.databinding.ItemNoteIconBinding
import eu.fliegendewurst.triliumdroid.service.Icon
import eu.fliegendewurst.triliumdroid.service.IconPacks
import kotlin.math.nextDown


object NoteIconDialog {
	private const val TAG = "NoteIconDialog"

	/**
	 * One icon of the picker grids: the class stored in the note's iconClass
	 * label, what draws it, and the lowercase terms the search finds it by.
	 */
	private class PickerIcon(
		val cssClass: String,
		val typeface: () -> Typeface,
		val glyph: String,
		val search: String = ""
	)

	/**
	 * An icon grid. The list is replaced as a whole on purpose: a search
	 * result swaps thousands of items, which a diff would take seconds for.
	 */
	private class GridAdapter(private val onClick: (PickerIcon) -> Unit) :
		RecyclerView.Adapter<GridAdapter.Holder>() {
		private var icons: List<PickerIcon> = emptyList()

		fun submit(icons: List<PickerIcon>) {
			this.icons = icons
			notifyDataSetChanged()
		}

		inner class Holder(val binding: ItemNoteIconBinding) : RecyclerView.ViewHolder(binding.root)

		override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
			ItemNoteIconBinding.inflate(LayoutInflater.from(parent.context), parent, false)
		)

		override fun getItemCount() = icons.size

		override fun onBindViewHolder(holder: Holder, position: Int) {
			val x = icons[position]
			holder.binding.icon.typeface = x.typeface()
			holder.binding.icon.text = x.glyph
			holder.binding.icon.setOnClickListener { onClick(x) }
		}
	}

	fun showDialogReturningIcon(
		activity: AppCompatActivity,
		callback: (String) -> Unit
	) {
		Log.d(TAG, "showing note icon dialog")
		val dialog = AlertDialog.Builder(activity)
			.setTitle(R.string.title_select_note_icon)
			.setView(R.layout.dialog_note_icon)
			.create()
		dialog.show()
		val context = dialog.context

		val displayMetrics: DisplayMetrics = activity.resources.displayMetrics
		val screenWidthDp = displayMetrics.widthPixels / displayMetrics.density
		val cols = ((screenWidthDp * .8F) / 48F).nextDown().toInt()

		fun grid() = GridAdapter { x ->
			dialog.dismiss()
			callback.invoke(x.cssClass)
		}

		// the icons other notes use
		val list2 = dialog.findViewById<RecyclerView>(R.id.list_frequent_icons)!!
		val adapter2 = grid()
		adapter2.submit(Icon.iconStatistics.orEmpty().mapNotNull { entry ->
			val iconClass = entry.first ?: return@mapNotNull null
			val icon = Icon.resolve(iconClass, context) ?: return@mapNotNull null
			PickerIcon(iconClass, { icon.typeface }, icon.glyph)
		})
		list2.setLayoutManager(GridLayoutManager(activity, cols))
		list2.adapter = adapter2

		// everything there is: boxicons and the color icon packs, narrowed by search and pack filter
		val boxicons = Icon.getBoxiconsTypeface(context)
		val boxiconsIcons = Icon.boxicons.map { (cssClass, glyph) ->
			val name = cssClass.substring(6)
			PickerIcon(cssClass, { boxicons }, glyph, "$name\n${name.replace('-', ' ')}")
		}
		IconPacks.ensureLoaded(context)
		val packIcons = IconPacks.pickerIcons().groupBy { it.pack }.mapValues { (_, icons) ->
			icons.map { icon ->
				// found by the manifest's keywords and by the icon name itself
				PickerIcon(icon.cssClass, { IconPacks.typefaceOf(icon) }, icon.glyph, "${icon.terms}${icon.name}")
			}
		}
		val everything = boxiconsIcons + packIcons.values.flatten()

		val list = dialog.findViewById<RecyclerView>(R.id.list_all_icons)!!
		val adapter = grid()
		val search = dialog.findViewById<EditText>(R.id.search_icons)!!
		// while searching, the results get the room of the "frequently used" grid
		val frequentBlocks = listOf(
			list2.parent as View, dialog.findViewById<View>(R.id.divider_frequently_used)!!
		)
		var pack: IconPacks.Pack? = null
		fun updateList() {
			val query = search.text.toString().trim().lowercase()
			val searching = query.isNotEmpty()
			for (block in frequentBlocks) {
				block.visibility = if (searching) View.GONE else View.VISIBLE
			}
			val candidates = pack?.let { packIcons.getValue(it) } ?: everything
			adapter.submit(if (query.isEmpty()) candidates else candidates.filter { it.search.contains(query) })
		}

		val packList = packIcons.keys.toList()
		val packFilter = dialog.findViewById<Spinner>(R.id.filter_icon_pack)!!
		packFilter.adapter = ArrayAdapter(
			context, android.R.layout.simple_spinner_item,
			listOf(context.getString(R.string.label_icon_pack_all), "Boxicons") + packList.map { it.title }
		).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
		packFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
			override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
				pack = packList.getOrNull(position - 2)
				updateList()
			}

			override fun onNothingSelected(parent: AdapterView<*>?) = Unit
		}
		// where the packs are left out (Android versions without COLRv1) there is nothing to filter
		packFilter.visibility = if (packList.isEmpty()) View.GONE else View.VISIBLE
		search.doAfterTextChanged { updateList() }
		list.setLayoutManager(GridLayoutManager(activity, cols))
		list.adapter = adapter
		updateList()

		// the search is optional: do not raise the keyboard over the icon grid
		dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
	}
}
