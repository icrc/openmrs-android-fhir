/*
* BSD 3-Clause License
*
* Redistribution and use in source and binary forms, with or without
* modification, are permitted provided that the following conditions are met:
*
* 1. Redistributions of source code must retain the above copyright notice, this
*    list of conditions and the following disclaimer.
*
* 2. Redistributions in binary form must reproduce the above copyright notice,
*    this list of conditions and the following disclaimer in the documentation
*    and/or other materials provided with the distribution.
*
* 3. Neither the name of the copyright holder nor the names of its
*    contributors may be used to endorse or promote products derived from
*    this software without specific prior written permission.
*
* THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
* AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
* IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
* DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
* FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
* DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
* SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
* CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
* OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
* OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
*/
package org.openmrs.android.fhir.forms

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.fhir.datacapture.QuestionnaireFragment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.hl7.fhir.r4.model.Questionnaire
import org.hl7.fhir.r4.model.QuestionnaireResponse
import timber.log.Timber

private const val CALCULATED_EXPRESSION =
  "http://hl7.org/fhir/uv/sdc/StructureDefinition/sdc-questionnaire-calculatedExpression"

/**
 * Keeps the calculated fields following their inputs: as soon as an input changes the field shows
 * the new value, also after Next, Review or Submit has been pressed. Two things of the form library
 * get in the way, both fixed here for the fields the user cannot edit.
 *
 * Next, Review and Submit add every answer of the page to the set of answers the library must not
 * calculate again (the ones the user typed over; it also decides which answers show their errors),
 * so from then on a calculated field stopped following its inputs. The answers have to stay in the
 * set while the page is checked, or the page would never count as checked and Next would not leave
 * it, so they are taken out afterwards, from a message posted by the next change of the form state.
 * An error on a calculated field shows when the page is checked and goes away at the next change.
 *
 * The library also writes the calculated value into the answer it already has, and a row is drawn
 * again only when its item differs from the previous one, so the new value stayed off the screen
 * until the row was scrolled away and back. A changed value is therefore put in a copy of the
 * answer and the form state is asked to be built once more, which draws the row again.
 *
 * The state is the library's private one, reached by reflection (the names are kept from shrinking,
 * see `proguard-rules.pro`); if the lookup fails the form is left as the library draws it.
 */
internal fun QuestionnaireFragment.keepCalculatedFieldsCurrent() {
  val fields =
    try {
      CalculatedFields(ViewModelProvider(this)[viewModelClass()])
    } catch (e: Exception) {
      Timber.w(e, "Calculated fields are not kept current: the form library has changed")
      return
    }
  if (fields.linkIds.isEmpty()) return
  viewLifecycleOwner.lifecycleScope.launch { fields.states.collect { fields.updateSoon() } }
}

private class CalculatedFields(private val viewModel: ViewModel) {
  private val handler = Handler(Looper.getMainLooper())
  private val shown = mutableMapOf<String, String>()

  @Suppress("UNCHECKED_CAST")
  private fun <T> field(name: String): T =
    viewModel.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(viewModel) as T

  private val frozen =
    field<MutableSet<QuestionnaireResponse.QuestionnaireResponseItemComponent>>(
      "modifiedQuestionnaireResponseItemSet",
    )
  private val response = field<QuestionnaireResponse>("questionnaireResponse")
  private val modificationCount = field<MutableStateFlow<Int>>("modificationCount")

  @Suppress("UNCHECKED_CAST")
  val states: Flow<Any?> =
    viewModel.javaClass.methods
      .first { it.name.startsWith("getQuestionnaireStateFlow") && it.parameterTypes.isEmpty() }
      .invoke(viewModel) as Flow<Any?>

  val linkIds: Set<String> =
    calculatedLinkIds(
      (viewModel.javaClass.methods
          .first { it.name.startsWith("getQuestionnaire\$") && it.parameterTypes.isEmpty() }
          .invoke(viewModel) as Questionnaire)
        .item,
    )

  /** After the message that changed the state is done, which includes the check of the page. */
  fun updateSoon() {
    handler.post {
      frozen.removeAll { it.linkId in linkIds }
      if (replaceChangedAnswers(response.item, "")) modificationCount.update { it + 1 }
    }
  }

  /** The first value seen of a field is the one drawn; only a later difference is replaced. */
  private fun replaceChangedAnswers(
    items: MutableList<QuestionnaireResponse.QuestionnaireResponseItemComponent>,
    path: String,
  ): Boolean {
    var replaced = false
    items.forEachIndexed { index, item ->
      val key = "$path/$index"
      if (item.linkId in linkIds) {
        val value = item.answer.joinToString { it.value?.primitiveValue().orEmpty() }
        val before = shown.put(key, value)
        if (before != null && before != value) {
          items[index] = item.copy()
          replaced = true
        }
      } else {
        replaced = replaceChangedAnswers(item.item, key) || replaced
      }
    }
    return replaced
  }

  private fun calculatedLinkIds(
    items: List<Questionnaire.QuestionnaireItemComponent>,
  ): Set<String> =
    items
      .flatMap { item ->
        val own =
          if (item.readOnly && item.hasExtension(CALCULATED_EXPRESSION)) {
            setOf(item.linkId)
          } else {
            emptySet()
          }
        own + calculatedLinkIds(item.item)
      }
      .toSet()
}

@Suppress("UNCHECKED_CAST")
private fun viewModelClass(): Class<ViewModel> =
  Class.forName("com.google.android.fhir.datacapture.QuestionnaireViewModel") as Class<ViewModel>
