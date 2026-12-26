package com.example.ja

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

/** A navigable field first; only an explicit OK/tap creates an editable text-input connection. */
@Composable
internal fun JaEntryField(
    value:String,onValueChange:(String)->Unit,modifier:Modifier=Modifier,
    label:@Composable (() -> Unit)?=null,singleLine:Boolean=true,
    keyboardOptions:KeyboardOptions=KeyboardOptions.Default,
    keyboardActions:KeyboardActions=KeyboardActions.Default,
    colors:TextFieldColors=OutlinedTextFieldDefaults.colors(),
    initiallyEditing:Boolean=false,
    navigationFocusColor:Color?=null
){
    var editing by remember { mutableStateOf(initiallyEditing) }
    var editValue by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    var focused by remember { mutableStateOf(false) }
    var hadEditFocus by remember { mutableStateOf(false) }
    val navigation=remember { FocusRequester() }
    val input=remember { FocusRequester() }
    val keyboard=LocalSoftwareKeyboardController.current
    var restore by remember { mutableStateOf(false) }
    fun finish(){keyboard?.hide();editing=false;hadEditFocus=false;restore=true}
    LaunchedEffect(editing){if(editing){withFrameNanos{};input.requestFocus();keyboard?.show()}}
    LaunchedEffect(restore){if(restore){withFrameNanos{};navigation.requestFocus();restore=false}}
    BackHandler(editing){finish()}
    Box(modifier.focusRequester(navigation).onFocusChanged{focused=it.isFocused}
        .then(if(focused&&!editing && navigationFocusColor == null)Modifier.border(2.dp,Color.White,RoundedCornerShape(4.dp)) else Modifier)
        .clickable(enabled=!editing){
            editValue=TextFieldValue(value, TextRange(value.length))
            editing=true
        }) {
        if(editing)OutlinedTextField(editValue,{ updated -> editValue=updated; onValueChange(updated.text) },Modifier.fillMaxWidth().focusRequester(input)
            .onFocusChanged{event->
                if(event.isFocused)hadEditFocus=true
                else if(hadEditFocus){keyboard?.hide();editing=false;hadEditFocus=false}
            },label=label,singleLine=singleLine,keyboardOptions=keyboardOptions,
            shape=if(navigationFocusColor != null) RoundedCornerShape(12.dp) else MaterialTheme.shapes.extraSmall,
            keyboardActions=KeyboardActions(
                onSearch={keyboardActions.onSearch?.invoke(this);finish()},
                onDone={keyboardActions.onDone?.invoke(this);finish()},
                onNext={keyboardActions.onNext?.invoke(this)?:defaultKeyboardAction(ImeAction.Next)},
                onPrevious={keyboardActions.onPrevious?.invoke(this)?:defaultKeyboardAction(ImeAction.Previous)},
                onGo={keyboardActions.onGo?.invoke(this);finish()},
                onSend={keyboardActions.onSend?.invoke(this);finish()}),colors=colors)
        else OutlinedTextField(value,{},Modifier.fillMaxWidth(),enabled=false,readOnly=true,label=label,singleLine=singleLine,
            shape=if(navigationFocusColor != null) RoundedCornerShape(12.dp) else MaterialTheme.shapes.extraSmall,
            colors=OutlinedTextFieldDefaults.colors(disabledTextColor=Color.White,
                disabledBorderColor=if(navigationFocusColor != null) (if(focused) navigationFocusColor else Color(0xFF39424D)) else Color.LightGray,
                disabledLabelColor=if(navigationFocusColor != null && focused) navigationFocusColor else Color.LightGray,
                disabledPlaceholderColor=Color.LightGray))
    }
}
